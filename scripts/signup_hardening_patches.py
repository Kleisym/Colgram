"""Track C Telegram-Src patches for signup hardening, resendCode safety, LoginPayView UX, and 3DS cookies."""
from __future__ import annotations

import os


def _patch_eol_variants(eol_patch_fn, filepath: str, anchors: list[str], replacement: str, desc: str) -> None:
    """Apply an idempotent EOL-normalized patch matching whichever anchor state the target file holds."""
    if os.path.exists(filepath):
        with open(filepath, "r", encoding="utf-8", errors="ignore") as f:
            norm = f.read().replace("\r\n", "\n")
        if replacement.replace("\r\n", "\n").strip() in norm:
            eol_patch_fn(filepath, replacement, replacement, desc)
            return
        for anchor in anchors:
            if anchor.replace("\r\n", "\n") in norm:
                eol_patch_fn(filepath, anchor, replacement, desc)
                return
    eol_patch_fn(filepath, anchors[-1], replacement, desc)


_SMS_FEE_RU_STRINGS = """    <string name="SMSFeeTitle">Плата за SMS</string>
    <string name="SMSFee1Title">Высокая стоимость SMS</string>
    <string name="SMSFee1Text">Операторы связи в вашей стране устанавливают для Telegram очень высокие тарифы на SMS.</string>
    <string name="SMSFee1TextCountry">Операторы связи в вашей стране (%s) устанавливают для Telegram очень высокие тарифы на SMS.</string>
    <string name="SMSFee2Title">Требуется подтверждение</string>
    <string name="SMSFee2Text">Telegram должен отправить вам SMS с кодом для подтверждения номера телефона.</string>
    <string name="SMSFee3Title">Поддержать через **Telegram Premium >**</string>
    <string name="SMSFee3Text">Оформите подписку Telegram Premium на 1 неделю, чтобы покрыть расходы на SMS.</string>
    <string name="SMSFee3TextDays_one">Оформите подписку Telegram Premium на %d день, чтобы покрыть расходы на SMS.</string>
    <string name="SMSFee3TextDays_other">Оформите подписку Telegram Premium на %d дн., чтобы покрыть расходы на SMS.</string>
    <string name="SMSFeePurchaseTitle">Подписаться за %s</string>
    <string name="SMSFeePurchaseText">Получить Telegram Premium на 1 неделю</string>
    <string name="SMSFeePurchaseTextDays_one">Получить Telegram Premium на %d день</string>
    <string name="SMSFeePurchaseTextDays_other">Получить Telegram Premium на %d дн.</string>
    <string name="SMSFeeContact">Возникли проблемы? **Напишите нам**</string>"""


def _patch_login_activity(repo_path: str, eol_patch_fn) -> None:
    login_act = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LoginActivity.java"
    )

    # 1. Allow Firebase / Play Integrity SMS challenge via ColgramQrAuthPolicy when Play Services
    #    are present and Max Anonymity is OFF (do not kill allow_firebase merely because legacy
    #    SAFETYNET_KEY is empty). Preserves LoginActivity.java:3262 and bypass_bg_patches line.
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            if (forceDisableSafetyNet || TextUtils.isEmpty(BuildVars.SAFETYNET_KEY)) {
                settings.allow_firebase = false;
            }
            // colgram-cg18-code-settings
            settings.allow_missed_call = AndroidUtilities.isSimAvailable();
            settings.allow_app_hash = false;""",
            """            if (forceDisableSafetyNet || TextUtils.isEmpty(BuildVars.SAFETYNET_KEY)) {
                settings.allow_firebase = false;
            }""",
        ],
        """            if (forceDisableSafetyNet) {
                settings.allow_firebase = false;
            } else {
                settings.allow_firebase = org.colgram.core.ColgramQrAuthPolicy.shouldAllowFirebaseSmsChallenge(
                        org.colgram.core.ColgramConfig.isMaxAnonymityEnabled(),
                        PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices());
            }
            // colgram-cg18-code-settings
            settings.allow_missed_call = AndroidUtilities.isSimAvailable();
            settings.allow_app_hash = false;""",
        "LoginActivity.java gate allow_firebase via ColgramQrAuthPolicy and restore allow_missed_call",
    )

    # 2. Fix all 7 TL_auth_resendCode / TL_auth_resetLoginEmail TL_auth_sentCodePaymentRequired
    #    ClassCastException crashes & silent drops across LoginActivitySmsView,
    #    LoginActivityEmailCodeView, and LoginActivityPhraseView.
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        private Bundle nextCodeParams;
        private TLRPC.TL_auth_sentCode nextCodeAuth;

        private boolean postedErrorColorTimeout;"""
        ],
        """        private Bundle nextCodeParams;
        private TLRPC.auth_SentCode nextCodeAuth;

        private boolean postedErrorColorTimeout;""",
        "LoginActivitySmsView widen nextCodeAuth to TLRPC.auth_SentCode",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                    ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
                        if (response != null) {
                            AndroidUtilities.runOnUIThread(() -> {
                                nextCodeParams = params;
                                nextCodeAuth = (TLRPC.TL_auth_sentCode) response;
                                if (nextCodeAuth.type instanceof TLRPC.TL_auth_sentCodeTypeSmsPhrase) {
                                    nextType = AUTH_TYPE_PHRASE;
                                } else if (nextCodeAuth.type instanceof TLRPC.TL_auth_sentCodeTypeSmsWord) {
                                    nextType = AUTH_TYPE_WORD;
                                }
                                fillNextCodeParams(nextCodeParams, nextCodeAuth);
                            });
                        } else if (error != null && error.text != null) {"""
        ],
        """                    ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
                        if (response instanceof TLRPC.auth_SentCode) {
                            AndroidUtilities.runOnUIThread(() -> {
                                nextCodeParams = params;
                                nextCodeAuth = (TLRPC.auth_SentCode) response;
                                if (nextCodeAuth.type instanceof TLRPC.TL_auth_sentCodeTypeSmsPhrase) {
                                    nextType = AUTH_TYPE_PHRASE;
                                } else if (nextCodeAuth.type instanceof TLRPC.TL_auth_sentCodeTypeSmsWord) {
                                    nextType = AUTH_TYPE_WORD;
                                }
                                fillNextCodeParams(nextCodeParams, nextCodeAuth);
                            });
                        } else if (error != null && error.text != null) {""",
        "LoginActivitySmsView problem-click resendCode handle auth_SentCode",
    )
    _sms_resend_norm = ""
    if os.path.exists(login_act):
        with open(login_act, "r", encoding="utf-8", errors="ignore") as _f:
            _sms_resend_norm = _f.read().replace("\r\n", "\n")
    # Upstream 13.4.6 already handles TL_auth_sentCode and TL_auth_sentCodePaymentRequired -> VIEW_PAY safely;
    # do NOT widen that instanceof to TLRPC.auth_SentCode or it would swallow payment-required responses.
    if "else if (response instanceof TLRPC.TL_auth_sentCodePaymentRequired)" not in _sms_resend_norm and "TLGen_auth_SentCode_sentCodePaymentRequired" not in _sms_resend_norm:
        _patch_eol_variants(
            eol_patch_fn,
            login_act,
            [
                """                nextPressed = false;
                if (error == null) {
                    nextCodeParams = params;
                    nextCodeAuth = (TLRPC.TL_auth_sentCode) response;
                    if (nextCodeAuth.type instanceof TLRPC.TL_auth_sentCodeTypeSmsPhrase) {
                        nextType = AUTH_TYPE_PHRASE;
                    } else if (nextCodeAuth.type instanceof TLRPC.TL_auth_sentCodeTypeSmsWord) {
                        nextType = AUTH_TYPE_WORD;
                    }
                    fillNextCodeParams(nextCodeParams, nextCodeAuth);
                } else {""",
            ],
            """                nextPressed = false;
                if (error == null) {
                    if (response instanceof TLRPC.auth_SentCode) {
                        nextCodeParams = params;
                        nextCodeAuth = (TLRPC.auth_SentCode) response;
                        if (nextCodeAuth.type instanceof TLRPC.TL_auth_sentCodeTypeSmsPhrase) {
                            nextType = AUTH_TYPE_PHRASE;
                        } else if (nextCodeAuth.type instanceof TLRPC.TL_auth_sentCodeTypeSmsWord) {
                            nextType = AUTH_TYPE_WORD;
                        }
                        fillNextCodeParams(nextCodeParams, nextCodeAuth);
                    }
                } else {""",
            "LoginActivitySmsView.resendCode handle auth_SentCode",
        )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                                if (response instanceof TLRPC.TL_auth_sentCode) {
                                    TLRPC.TL_auth_sentCode sentCode = (TLRPC.TL_auth_sentCode) response;
                                    if (sentCode.type instanceof TLRPC.TL_auth_sentCodeTypeEmailCode) {
                                        sentCode.type.email_pattern = currentParams.getString("emailPattern");
                                        resetRequestPending = true;
                                    }
                                    fillNextCodeParams(params, sentCode);
                                } else if (error != null && error.text != null) {"""
        ],
        """                            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                                if (response instanceof TLRPC.auth_SentCode) {
                                    TLRPC.auth_SentCode sentCode = (TLRPC.auth_SentCode) response;
                                    if (sentCode.type instanceof TLRPC.TL_auth_sentCodeTypeEmailCode) {
                                        sentCode.type.email_pattern = currentParams.getString("emailPattern");
                                        resetRequestPending = true;
                                    }
                                    fillNextCodeParams(params, sentCode);
                                } else if (error != null && error.text != null) {""",
        "LoginActivityEmailCodeView cantAccessEmail reset handle auth_SentCode",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (response instanceof TLRPC.TL_auth_sentCode) {
                            TLRPC.TL_auth_sentCode sentCode = (TLRPC.TL_auth_sentCode) response;
                            fillNextCodeParams(params, sentCode);
                        } else if (error != null && error.text != null) {"""
        ],
        """                ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (response instanceof TLRPC.auth_SentCode) {
                            TLRPC.auth_SentCode sentCode = (TLRPC.auth_SentCode) response;
                            fillNextCodeParams(params, sentCode);
                        } else if (error != null && error.text != null) {""",
        "LoginActivityEmailCodeView resendCodeView handle auth_SentCode",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                requestingEmailReset = false;
                if (response instanceof TLRPC.TL_auth_sentCode) {
                    TLRPC.TL_auth_sentCode sentCode = (TLRPC.TL_auth_sentCode) response;
                    fillNextCodeParams(params, sentCode);
                } else if (error != null && error.text != null) {"""
        ],
        """                requestingEmailReset = false;
                if (response instanceof TLRPC.auth_SentCode) {
                    TLRPC.auth_SentCode sentCode = (TLRPC.auth_SentCode) response;
                    fillNextCodeParams(params, sentCode);
                } else if (error != null && error.text != null) {""",
        "LoginActivityEmailCodeView.requestEmailReset handle auth_SentCode",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        private Bundle nextCodeParams;
        private TLRPC.TL_auth_sentCode nextCodeAuth;

        public LoginActivityPhraseView(Context context, @AuthType int type) {"""
        ],
        """        private Bundle nextCodeParams;
        private TLRPC.auth_SentCode nextCodeAuth;

        public LoginActivityPhraseView(Context context, @AuthType int type) {""",
        "LoginActivityPhraseView widen nextCodeAuth to TLRPC.auth_SentCode",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                        if (response != null) {
                            nextCodeParams = params;
                            nextCodeAuth = (TLRPC.TL_auth_sentCode) response;
                            fillNextCodeParams(nextCodeParams, nextCodeAuth);
                        } else if (error != null && error.text != null) {"""
        ],
        """                        if (response instanceof TLRPC.auth_SentCode) {
                            nextCodeParams = params;
                            nextCodeAuth = (TLRPC.auth_SentCode) response;
                            fillNextCodeParams(nextCodeParams, nextCodeAuth);
                        } else if (error != null && error.text != null) {""",
        "LoginActivityPhraseView timeText resend handle auth_SentCode",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                nextPressed = false;
                if (error == null) {
                    fillNextCodeParams(params, (TLRPC.TL_auth_sentCode) response);
                } else {"""
        ],
        """                nextPressed = false;
                if (error == null) {
                    if (response instanceof TLRPC.auth_SentCode) {
                        fillNextCodeParams(params, (TLRPC.auth_SentCode) response);
                    }
                } else {""",
        "LoginActivityPhraseView.resendCode handle auth_SentCode",
    )

    # 3. Fix VIEW_PAY top-right collision with Colgram proxy/cloak floating controls.
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            final boolean needsTopMargin = a != VIEW_PAY;
            slideViewsContainer.addView(views[a], LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.CENTER, AndroidUtilities.isTablet() ? 26 : 18, needsTopMargin ? 30 : 0, AndroidUtilities.isTablet() ? 26 : 18, 0));"""
        ],
        """            final int topMarginDp = a == VIEW_PAY ? 56 : 30;
            slideViewsContainer.addView(views[a], LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.CENTER, AndroidUtilities.isTablet() ? 26 : 18, topMarginDp, AndroidUtilities.isTablet() ? 26 : 18, 0));""",
        "LoginActivity VIEW_PAY top margin clears top-right proxy and cloak controls",
    )

    # 4. Fix LoginPayView: needBackButton() -> true, scrollable escape-hatch card,
    #    optionsButton top-right spacing, and support_email_address bundle key typo.
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """    public class LoginPayView extends SlideView {

        private StarParticlesView starParticlesView;
        private ImageView optionsButton;
        private ButtonWithCounterView button;

        private ExplainStarsSheet.FeatureCell[] cells = new ExplainStarsSheet.FeatureCell[3];

        public LoginPayView(Context context) {
            super(context);

            setOrientation(VERTICAL);
            setClipChildren(false);
            setClipToPadding(false);
            setPadding(0, 0, 0, dp(16));

            final FrameLayout topView = new FrameLayout(context);
            topView.setClipChildren(false);
            topView.setClipToPadding(false);
            addView(topView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 200));"""
        ],
        """    public class LoginPayView extends SlideView {

        private StarParticlesView starParticlesView;
        private ImageView optionsButton;
        private ButtonWithCounterView button;
        private TextView titleTextView;
        private View colgramPayEscapeCard;

        private ExplainStarsSheet.FeatureCell[] cells = new ExplainStarsSheet.FeatureCell[3];

        @Override
        public boolean needBackButton() {
            return true;
        }

        @Override
        public boolean onBackPressed(boolean force) {
            stopPoll();
            return super.onBackPressed(force);
        }

        @Override
        public void onShow() {
            super.onShow();
            ColgramLoginPayHelper.updatePayEscapeHatchCard(colgramPayEscapeCard);
        }

        @Override
        public void updateColors() {
            super.updateColors();
            if (titleTextView != null) {
                titleTextView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            }
            if (optionsButton != null) {
                optionsButton.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider), PorterDuff.Mode.SRC_IN));
            }
            ColgramLoginPayHelper.updatePayEscapeHatchCard(colgramPayEscapeCard);
        }

        public LoginPayView(Context context) {
            super(context);

            setOrientation(VERTICAL);
            setClipChildren(false);
            setClipToPadding(false);
            setPadding(0, 0, 0, dp(16));

            final ScrollView payScrollView = new ScrollView(context);
            payScrollView.setVerticalScrollBarEnabled(false);
            payScrollView.setFillViewport(true);
            payScrollView.setClipChildren(false);
            payScrollView.setClipToPadding(false);
            addView(payScrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

            final LinearLayout payScrollContent = new LinearLayout(context);
            payScrollContent.setOrientation(VERTICAL);
            payScrollContent.setClipChildren(false);
            payScrollContent.setClipToPadding(false);
            payScrollView.addView(payScrollContent, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

            final FrameLayout topView = new FrameLayout(context);
            topView.setClipChildren(false);
            topView.setClipToPadding(false);
            payScrollContent.addView(topView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 200));""",
        "LoginPayView needBackButton scroll wrapper and lifecycle hooks",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            topView.addView(optionsButton, LayoutHelper.createFrame(32, 32, Gravity.RIGHT | Gravity.TOP, 0, 16, -2, 0));"""
        ],
        """            topView.addView(optionsButton, LayoutHelper.createFrame(32, 32, Gravity.RIGHT | Gravity.TOP, 0, 8, 0, 0));""",
        "LoginPayView adjust optionsButton top margin below floating bar",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            TextView textView = new TextView(context);
            textView.setText(getString(R.string.SMSFeeTitle));
            ThemeBind.textColor(textView, Theme.key_windowBackgroundWhiteBlackText);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
            textView.setTypeface(AndroidUtilities.bold());
            textView.setGravity(Gravity.CENTER);
            topView.addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 16, 152, 16, 0));

            cells[0] = new ExplainStarsSheet.FeatureCell(context, ExplainStarsSheet.FeatureCell.STYLE_SHEET, resourceProvider);
            cells[0].set(R.drawable.menu_high_price, getString(R.string.SMSFee1Title), getString(R.string.SMSFee1Text));
            addView(cells[0], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP, 0, 0, 0, 6));

            cells[1] = new ExplainStarsSheet.FeatureCell(context, ExplainStarsSheet.FeatureCell.STYLE_SHEET, resourceProvider);
            cells[1].set(R.drawable.menu_feature_code, getString(R.string.SMSFee2Title), getString(R.string.SMSFee2Text));
            addView(cells[1], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP, 0, 0, 0, 6));

            cells[2] = new ExplainStarsSheet.FeatureCell(context, ExplainStarsSheet.FeatureCell.STYLE_SHEET, resourceProvider);
            cells[2].set(R.drawable.menu_feature_hands, AndroidUtilities.replaceArrows(replaceSingleTag(getString(R.string.SMSFee3Title), () -> {
                final PremiumPreviewFragment fragment = new PremiumPreviewFragment("sms");
                fragment.setCurrentAccount(currentAccount);
                presentFragment(fragment);
            }), true, dp(8f / 3f), dp(1)), getString(R.string.SMSFee3Text));
            addView(cells[2], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP, 0, 0, 0, 6));

            addView(new Space(context), LayoutHelper.createLinear(0, 0, 1, Gravity.FILL));

            button = new ButtonWithCounterView(context, null).setRound();
            button.setLoading(true);
            addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.FILL_HORIZONTAL, 0, 16, 0, 16));""",
            """            TextView textView = new TextView(context);
            textView.setText(getString(R.string.SMSFeeTitle));
            textView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
            textView.setTypeface(AndroidUtilities.bold());
            textView.setGravity(Gravity.CENTER);
            topView.addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 16, 152, 16, 0));

            cells[0] = new ExplainStarsSheet.FeatureCell(context, ExplainStarsSheet.FeatureCell.STYLE_SHEET, resourceProvider);
            cells[0].set(R.drawable.menu_high_price, getString(R.string.SMSFee1Title), getString(R.string.SMSFee1Text));
            addView(cells[0], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP, 0, 0, 0, 6));

            cells[1] = new ExplainStarsSheet.FeatureCell(context, ExplainStarsSheet.FeatureCell.STYLE_SHEET, resourceProvider);
            cells[1].set(R.drawable.menu_feature_code, getString(R.string.SMSFee2Title), getString(R.string.SMSFee2Text));
            addView(cells[1], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP, 0, 0, 0, 6));

            cells[2] = new ExplainStarsSheet.FeatureCell(context, ExplainStarsSheet.FeatureCell.STYLE_SHEET, resourceProvider);
            cells[2].set(R.drawable.menu_feature_hands, AndroidUtilities.replaceArrows(replaceSingleTag(getString(R.string.SMSFee3Title), () -> {
                final PremiumPreviewFragment fragment = new PremiumPreviewFragment("sms");
                fragment.setCurrentAccount(currentAccount);
                presentFragment(fragment);
            }), true, dp(8f / 3f), dp(1)), getString(R.string.SMSFee3Text));
            addView(cells[2], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP, 0, 0, 0, 6));

            addView(new Space(context), LayoutHelper.createLinear(0, 0, 1, Gravity.FILL));

            button = new ButtonWithCounterView(context, null).setRound();
            button.setLoading(true);
            addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.FILL_HORIZONTAL, 0, 16, 0, 16));""",
        ],
        """            TextView textView = new TextView(context);
            titleTextView = textView;
            textView.setText(getString(R.string.SMSFeeTitle));
            ThemeBind.textColor(textView, Theme.key_windowBackgroundWhiteBlackText);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
            textView.setTypeface(AndroidUtilities.bold());
            textView.setGravity(Gravity.CENTER);
            topView.addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 16, 152, 16, 0));

            cells[0] = new ExplainStarsSheet.FeatureCell(context, ExplainStarsSheet.FeatureCell.STYLE_SHEET, resourceProvider);
            cells[0].set(R.drawable.menu_high_price, getString(R.string.SMSFee1Title), getString(R.string.SMSFee1Text));
            payScrollContent.addView(cells[0], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP, 0, 0, 0, 6));

            cells[1] = new ExplainStarsSheet.FeatureCell(context, ExplainStarsSheet.FeatureCell.STYLE_SHEET, resourceProvider);
            cells[1].set(R.drawable.menu_feature_code, getString(R.string.SMSFee2Title), getString(R.string.SMSFee2Text));
            payScrollContent.addView(cells[1], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP, 0, 0, 0, 6));

            cells[2] = new ExplainStarsSheet.FeatureCell(context, ExplainStarsSheet.FeatureCell.STYLE_SHEET, resourceProvider);
            cells[2].set(R.drawable.menu_feature_hands, AndroidUtilities.replaceArrows(replaceSingleTag(getString(R.string.SMSFee3Title), () -> {
                final PremiumPreviewFragment fragment = new PremiumPreviewFragment("sms");
                fragment.setCurrentAccount(currentAccount);
                presentFragment(fragment);
            }), true, dp(8f / 3f), dp(1)), getString(R.string.SMSFee3Text));
            payScrollContent.addView(cells[2], LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP, 0, 0, 0, 10));

            colgramPayEscapeCard = ColgramLoginPayHelper.createPayEscapeHatchCard(
                    LoginActivity.this, currentAccount, () -> LoginActivity.this.updateColors());
            payScrollContent.addView(colgramPayEscapeCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.FILL_HORIZONTAL | Gravity.TOP, 0, 0, 0, 12));

            button = new ButtonWithCounterView(context, null).setRound();
            button.setLoading(true);
            addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.FILL_HORIZONTAL, 0, 12, 0, 8));""",
        "LoginPayView wire ColgramLoginPayHelper escape-hatch card in scroll body",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            final String support_email_email = params == null ? null : params.getString("support_email_email");
            final String support_email_subject = params == null ? null : params.getString("support_email_subject");"""
        ],
        """            ColgramLoginPayHelper.updatePayEscapeHatchCard(colgramPayEscapeCard);
            final String support_email_address = params == null ? null : params.getString("support_email_address");
            final String support_email_subject = params == null ? null : params.getString("support_email_subject");""",
        "LoginPayView.setParams fix support_email_address key and refresh escape card",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                            if (!TextUtils.isEmpty(support_email_email)) {
                                mailer.putExtra(Intent.EXTRA_EMAIL, new String[]{support_email_email});"""
        ],
        """                            if (!TextUtils.isEmpty(support_email_address)) {
                                mailer.putExtra(Intent.EXTRA_EMAIL, new String[]{support_email_address});""",
        "LoginPayView.setParams pass support_email_address to mail intent",
    )

    # 5. Mount non-blocking foreign-proxy egress warning banner on PhoneView
    #    (strictly preserving all test_login_phone_patches.py anchors).
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        private LinkSpanDrawable.LinksTextView subtitleView;
        private LinearLayout colgramHeaderBadge;"""
        ],
        """        private LinkSpanDrawable.LinksTextView subtitleView;
        private LinearLayout colgramHeaderBadge;
        private View colgramEgressBanner;""",
        "PhoneView declare colgramEgressBanner field",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            countryButton = new TextViewSwitcher(context);"""
        ],
        """            colgramEgressBanner = ColgramLoginPayHelper.createPhoneEgressBanner(LoginActivity.this);
            addView(colgramEgressBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 16, 4, 16, 4));

            countryButton = new TextViewSwitcher(context);""",
        "PhoneView mount ColgramLoginPayHelper foreign-proxy egress banner",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            updateColgramButtonsTheme();
            for (int i = 0; i < countryButton.getChildCount(); i++) {"""
        ],
        """            updateColgramButtonsTheme();
            ColgramLoginPayHelper.updatePhoneEgressBanner(colgramEgressBanner);
            for (int i = 0; i < countryButton.getChildCount(); i++) {""",
        "PhoneView.updateColors refresh colgramEgressBanner",
    )
    _phone_on_attach_norm = ""
    if os.path.exists(login_act):
        with open(login_act, "r", encoding="utf-8", errors="ignore") as _f:
            _phone_on_attach_norm = _f.read().replace("\r\n", "\n")
    _phone_obs_call = (
        "NotificationCenter.getGlobalInstance().addWeakObserver(this, NotificationCenter.emojiLoaded);"
        if "addWeakObserver(this, NotificationCenter.emojiLoaded);" in _phone_on_attach_norm
        else "NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.emojiLoaded);"
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            f"""        @Override
        protected void onAttachedToWindow() {{
            super.onAttachedToWindow();
            {_phone_obs_call}
        }}""",
            f"""        public void refreshColgramEgressBanner() {{
            ColgramLoginPayHelper.updatePhoneEgressBanner(colgramEgressBanner);
        }}

        @Override
        public void onShow() {{
            super.onShow();
            refreshColgramEgressBanner();
        }}

        @Override
        protected void onAttachedToWindow() {{
            super.onAttachedToWindow();
            {_phone_obs_call}
            refreshColgramEgressBanner();
        }}""",
        ],
        f"""        public void refreshColgramEgressBanner() {{
            ColgramLoginPayHelper.updatePhoneEgressBanner(colgramEgressBanner);
        }}

        @Override
        protected void onAttachedToWindow() {{
            super.onAttachedToWindow();
            {_phone_obs_call}
            refreshColgramEgressBanner();
        }}""",
        "PhoneView refresh colgramEgressBanner onAttachedToWindow",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        @Override
        public void onShow() {
            super.onShow();
            fillNumber();
            if (syncContactsBox != null) {"""
        ],
        """        @Override
        public void onShow() {
            super.onShow();
            fillNumber();
            refreshColgramEgressBanner();
            if (syncContactsBox != null) {""",
        "PhoneView.onShow refresh colgramEgressBanner",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """    private void updateProxyButton(boolean animated, boolean force) {
        // COLGRAM_LOGIN_NETWORK_MENU = 2
        // This is navigation, not a warning shown only while the network fails.
        if (proxyDrawable == null || proxyButtonView == null) {
            return;
        }"""
        ],
        """    private void updateProxyButton(boolean animated, boolean force) {
        // COLGRAM_LOGIN_NETWORK_MENU = 2
        // This is navigation, not a warning shown only while the network fails.
        if (proxyDrawable == null || proxyButtonView == null) {
            return;
        }
        if (views != null && views.length > VIEW_PHONE_INPUT && views[VIEW_PHONE_INPUT] instanceof PhoneView) {
            ((PhoneView) views[VIEW_PHONE_INPUT]).refreshColgramEgressBanner();
        }""",
        "LoginActivity.updateProxyButton refresh PhoneView egress banner",
    )

    # 6. Top-right visual overlap fix (Bug #6 + CG21 shield flicker fix):
    #    - Initialize radialProgressView as View.INVISIBLE (default View.VISIBLE previously tripped
    #      colgramShouldHideProxyButton() on launch even at alpha=0).
    #    - Require visibility == VISIBLE && alpha > 0.05f for both emailChangeSkipButton and radialProgressView.
    #    - Handle onAnimationCancel / onAnimationEnd & early-cancel grace path in showEditDoneProgress so
    #      proxyButtonView always restores cleanly to VISIBLE + alpha=1f when progress ends/cancels.
    #    Strictly preserves the trailing 3 lines of updateProxyButton for session_hygiene_patches.py!
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        radialProgressView = new RadialProgressView(context);
        radialProgressView.setSize(AndroidUtilities.dp(20));
        radialProgressView.setAlpha(0);
        radialProgressView.setScaleX(0.1f);
        radialProgressView.setScaleY(0.1f);"""
        ],
        """        radialProgressView = new RadialProgressView(context);
        radialProgressView.setSize(AndroidUtilities.dp(20));
        radialProgressView.setAlpha(0);
        radialProgressView.setVisibility(View.INVISIBLE);
        radialProgressView.setScaleX(0.1f);
        radialProgressView.setScaleY(0.1f);""",
        "LoginActivity initialize radialProgressView INVISIBLE",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        proxyDrawable.setConnected(proxyEnabled, connected, animated);
        if (showProxyButtonDelayed != null) {
            AndroidUtilities.cancelRunOnUIThread(showProxyButtonDelayed);
            showProxyButtonDelayed = null;
        }"""
        ],
        """        proxyDrawable.setConnected(proxyEnabled, connected, animated);
        if (showProxyButtonDelayed != null) {
            AndroidUtilities.cancelRunOnUIThread(showProxyButtonDelayed);
            showProxyButtonDelayed = null;
        }
        if (colgramShouldHideProxyButton()) {
            proxyButtonView.animate().cancel();
            proxyButtonVisible = false;
            proxyButtonView.setVisibility(View.GONE);
            proxyButtonView.setAlpha(0f);
            return;
        }""",
        "LoginActivity.updateProxyButton hide proxyButtonView when skip or progress visible",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """    private boolean colgramShouldHideProxyButton() {
        if (emailChangeSkipButton != null) {
            return true;
        }
        return radialProgressView != null
                && (radialProgressView.getVisibility() == View.VISIBLE || radialProgressView.getAlpha() > 0.05f);
    }

    private boolean proxyButtonVisible;
    private Runnable showProxyButtonDelayed;""",
            """    private boolean proxyButtonVisible;
    private Runnable showProxyButtonDelayed;"""
        ],
        """    private boolean colgramShouldHideProxyButton() {
        if (emailChangeSkipButton != null
                && emailChangeSkipButton.getVisibility() == View.VISIBLE
                && emailChangeSkipButton.getAlpha() > 0.05f) {
            return true;
        }
        if (doneProgressVisible != null
                && doneProgressVisible.length > DONE_TYPE_ACTION
                && doneProgressVisible[DONE_TYPE_ACTION]) {
            return true;
        }
        return radialProgressView != null
                && radialProgressView.getVisibility() == View.VISIBLE
                && radialProgressView.getAlpha() > 0.05f;
    }

    private boolean proxyButtonVisible;
    private Runnable showProxyButtonDelayed;""",
        "LoginActivity add colgramShouldHideProxyButton helper",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                if (postedEditDoneCallback[currentDoneType]) {
                    AndroidUtilities.cancelRunOnUIThread(editDoneCallback[currentDoneType]);
                    postedEditDoneCallback[currentDoneType] = false;
                    return;
                } else if (show) {"""
        ],
        """                if (postedEditDoneCallback[currentDoneType]) {
                    AndroidUtilities.cancelRunOnUIThread(editDoneCallback[currentDoneType]);
                    postedEditDoneCallback[currentDoneType] = false;
                    if (!show && proxyButtonView != null && !colgramShouldHideProxyButton()) {
                        proxyButtonView.animate().cancel();
                        proxyButtonVisible = true;
                        proxyButtonView.setVisibility(View.VISIBLE);
                        proxyButtonView.setAlpha(1f);
                    }
                    return;
                } else if (show) {""",
        "LoginActivity.showEditDoneProgress restore proxyButtonView on early grace cancel",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        if (animated) {
            doneItemAnimation = new AnimatorSet();
            ValueAnimator animator = ValueAnimator.ofFloat(show ? 0 : 1, show ? 1 : 0);
            animator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationStart(Animator animation) {
                    if (show) {
                        radialProgressView.setVisibility(View.VISIBLE);
                    } else if (proxyButtonView != null && emailChangeSkipButton == null) {
                        proxyButtonView.animate().cancel();
                        proxyButtonView.setVisibility(View.VISIBLE);
                    }
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (!show) {
                        radialProgressView.setVisibility(View.INVISIBLE);
                    }
                    if (proxyButtonView != null) {
                        boolean hideProxy = emailChangeSkipButton != null || doneProgressVisible[DONE_TYPE_ACTION];
                        proxyButtonVisible = !hideProxy;
                        proxyButtonView.setVisibility(hideProxy ? View.GONE : View.VISIBLE);
                        proxyButtonView.setAlpha(hideProxy ? 0f : 1f);
                    }

                    if (doneItemAnimation != null && doneItemAnimation.equals(animation)) {
                        doneItemAnimation = null;
                    }
                }
            });
            animator.addUpdateListener(animation -> {
                float val = (float) animation.getAnimatedValue();
                float scale = 0.1f + 0.9f * val;
                radialProgressView.setScaleX(scale);
                radialProgressView.setScaleY(scale);
                radialProgressView.setAlpha(val);
                if (proxyButtonView != null && emailChangeSkipButton == null) {
                    proxyButtonView.setAlpha(1f - val);
                }
            });
            doneItemAnimation.playTogether(animator);
            doneItemAnimation.setDuration(150);
            doneItemAnimation.start();
        } else {
            if (show) {
                radialProgressView.setVisibility(View.VISIBLE);
                radialProgressView.setScaleX(1.0f);
                radialProgressView.setScaleY(1.0f);
                radialProgressView.setAlpha(1.0f);
                if (proxyButtonView != null) {
                    proxyButtonView.animate().cancel();
                    proxyButtonVisible = false;
                    proxyButtonView.setVisibility(View.GONE);
                    proxyButtonView.setAlpha(0f);
                }
            } else {
                radialProgressView.setTag(null);
                radialProgressView.setVisibility(View.INVISIBLE);
                radialProgressView.setScaleX(0.1f);
                radialProgressView.setScaleY(0.1f);
                radialProgressView.setAlpha(0.0f);
                if (proxyButtonView != null && emailChangeSkipButton == null) {
                    proxyButtonView.animate().cancel();
                    proxyButtonVisible = true;
                    proxyButtonView.setVisibility(View.VISIBLE);
                    proxyButtonView.setAlpha(1f);
                }
            }
        }""",
            """        if (animated) {
            doneItemAnimation = new AnimatorSet();
            ValueAnimator animator = ValueAnimator.ofFloat(show ? 0 : 1, show ? 1 : 0);
            animator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationStart(Animator animation) {
                    if (show) {
                        radialProgressView.setVisibility(View.VISIBLE);
                    }
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (!show) {
                        radialProgressView.setVisibility(View.INVISIBLE);
                    }

                    if (doneItemAnimation != null && doneItemAnimation.equals(animation)) {
                        doneItemAnimation = null;
                    }
                }
            });
            animator.addUpdateListener(animation -> {
                float val = (float) animation.getAnimatedValue();
                float scale = 0.1f + 0.9f * val;
                radialProgressView.setScaleX(scale);
                radialProgressView.setScaleY(scale);
                radialProgressView.setAlpha(val);
            });
            doneItemAnimation.playTogether(animator);
            doneItemAnimation.setDuration(150);
            doneItemAnimation.start();
        } else {
            if (show) {
                radialProgressView.setVisibility(View.VISIBLE);
                radialProgressView.setScaleX(1.0f);
                radialProgressView.setScaleY(1.0f);
                radialProgressView.setAlpha(1.0f);
            } else {
                radialProgressView.setTag(null);
                radialProgressView.setVisibility(View.INVISIBLE);
                radialProgressView.setScaleX(0.1f);
                radialProgressView.setScaleY(0.1f);
                radialProgressView.setAlpha(0.0f);
            }
        }"""
        ],
        """        if (animated) {
            final AnimatorSet colgramAnimSet = new AnimatorSet();
            doneItemAnimation = colgramAnimSet;
            ValueAnimator animator = ValueAnimator.ofFloat(show ? 0 : 1, show ? 1 : 0);
            animator.addListener(new AnimatorListenerAdapter() {
                private boolean colgramCanceled;

                @Override
                public void onAnimationStart(Animator animation) {
                    if (show) {
                        radialProgressView.setVisibility(View.VISIBLE);
                    } else if (proxyButtonView != null
                            && !(emailChangeSkipButton != null
                                    && emailChangeSkipButton.getVisibility() == View.VISIBLE
                                    && emailChangeSkipButton.getAlpha() > 0.05f)) {
                        proxyButtonView.animate().cancel();
                        proxyButtonView.setVisibility(View.VISIBLE);
                    }
                }

                @Override
                public void onAnimationCancel(Animator animation) {
                    colgramCanceled = true;
                    if (!show) {
                        radialProgressView.setVisibility(View.INVISIBLE);
                        radialProgressView.setScaleX(0.1f);
                        radialProgressView.setScaleY(0.1f);
                        radialProgressView.setAlpha(0.0f);
                    }
                    if (proxyButtonView != null) {
                        if (!show && !colgramShouldHideProxyButton()) {
                            proxyButtonView.animate().cancel();
                            proxyButtonVisible = true;
                            proxyButtonView.setVisibility(View.VISIBLE);
                            proxyButtonView.setAlpha(1f);
                        } else if (colgramShouldHideProxyButton()) {
                            proxyButtonView.animate().cancel();
                            proxyButtonVisible = false;
                            proxyButtonView.setVisibility(View.GONE);
                            proxyButtonView.setAlpha(0f);
                        }
                    }
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (!colgramCanceled) {
                        if (!show) {
                            radialProgressView.setVisibility(View.INVISIBLE);
                            radialProgressView.setScaleX(0.1f);
                            radialProgressView.setScaleY(0.1f);
                            radialProgressView.setAlpha(0.0f);
                        }
                        if (proxyButtonView != null) {
                            boolean hideProxy = colgramShouldHideProxyButton();
                            proxyButtonVisible = !hideProxy;
                            proxyButtonView.setVisibility(hideProxy ? View.GONE : View.VISIBLE);
                            proxyButtonView.setAlpha(hideProxy ? 0f : 1f);
                        }
                    }
                    if (doneItemAnimation == colgramAnimSet) {
                        doneItemAnimation = null;
                    }
                }
            });
            animator.addUpdateListener(animation -> {
                float val = (float) animation.getAnimatedValue();
                float scale = 0.1f + 0.9f * val;
                radialProgressView.setScaleX(scale);
                radialProgressView.setScaleY(scale);
                radialProgressView.setAlpha(val);
                if (proxyButtonView != null
                        && !(emailChangeSkipButton != null
                                && emailChangeSkipButton.getVisibility() == View.VISIBLE
                                && emailChangeSkipButton.getAlpha() > 0.05f)) {
                    proxyButtonView.setAlpha(1f - val);
                }
            });
            colgramAnimSet.playTogether(animator);
            colgramAnimSet.setDuration(150);
            colgramAnimSet.start();
        } else {
            if (show) {
                radialProgressView.setVisibility(View.VISIBLE);
                radialProgressView.setScaleX(1.0f);
                radialProgressView.setScaleY(1.0f);
                radialProgressView.setAlpha(1.0f);
                if (proxyButtonView != null) {
                    proxyButtonView.animate().cancel();
                    proxyButtonVisible = false;
                    proxyButtonView.setVisibility(View.GONE);
                    proxyButtonView.setAlpha(0f);
                }
            } else {
                radialProgressView.setTag(null);
                radialProgressView.setVisibility(View.INVISIBLE);
                radialProgressView.setScaleX(0.1f);
                radialProgressView.setScaleY(0.1f);
                radialProgressView.setAlpha(0.0f);
                if (proxyButtonView != null
                        && !(emailChangeSkipButton != null
                                && emailChangeSkipButton.getVisibility() == View.VISIBLE
                                && emailChangeSkipButton.getAlpha() > 0.05f)) {
                    proxyButtonView.animate().cancel();
                    proxyButtonVisible = true;
                    proxyButtonView.setVisibility(View.VISIBLE);
                    proxyButtonView.setAlpha(1f);
                }
            }
        }""",
        "LoginActivity.showEditDoneProgress fade/hide proxyButtonView while radialProgressView visible",
    )

    # 7. Gmail / Google Sign-In UX fixes:
    #    - Hide dead Google Sign-In button/container on non-official packages via ColgramLoginPayHelper.isOfficialGoogleSignInSupported()
    #    - Fix NotificationCenter.onActivityResultReceived observer leak & request-code guard
    #    - Add AUTOFILL_HINT_EMAIL_ADDRESS on emailField & 1-tap "Открыть почту" on EmailCodeView
    #    - Preserve BOTH ColgramLoginPayHelper.onGoogleSignInApiException( call sites (L12)
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        private TextView signInWithGoogleView;
        private LoginOrView loginOrView;
        private RLottieImageView inboxImageView;"""
        ],
        """        private TextView signInWithGoogleView;
        private LoginOrView loginOrView;
        private FrameLayout bottomContainer;
        private RLottieImageView inboxImageView;
        private NotificationCenter.NotificationCenterDelegate colgramGoogleDelegate;""",
        "LoginActivitySetupEmail promote bottomContainer and colgramGoogleDelegate fields",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            emailField.setInputType(EditorInfo.TYPE_CLASS_TEXT | EditorInfo.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
            emailField.setOnFocusChangeListener((v, hasFocus) -> emailOutlineView.animateSelection(hasFocus ? 1f : 0f));"""
        ],
        """            emailField.setInputType(EditorInfo.TYPE_CLASS_TEXT | EditorInfo.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
            if (Build.VERSION.SDK_INT >= 26) {
                emailField.setAutofillHints(View.AUTOFILL_HINT_EMAIL_ADDRESS);
                emailField.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_YES);
            }
            emailField.setOnFocusChangeListener((v, hasFocus) -> emailOutlineView.animateSelection(hasFocus ? 1f : 0f));""",
        "LoginActivitySetupEmail add AUTOFILL_HINT_EMAIL_ADDRESS on emailField",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            FrameLayout bottomContainer = new FrameLayout(context);
            bottomContainer.addView(signInWithGoogleView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM | Gravity.LEFT, 0, 0, 0, 24));
            bottomContainer.addView(loginOrView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 16, Gravity.BOTTOM | Gravity.LEFT, 0, 0, 0, 70));
            loginOrView.setMeasureAfter(signInWithGoogleView);
            addView(bottomContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            VerticalPositionAutoAnimator.attach(bottomContainer);

            bottomContainer.setOnClickListener(view -> {
                NotificationCenter.getGlobalInstance().addObserver(new NotificationCenter.NotificationCenterDelegate() {
                    @Override
                    public void didReceivedNotification(int id, int account, Object... args) {
                        int request = (int) args[0];
                        int result = (int) args[1];
                        Intent data = (Intent) args[2];
                        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.onActivityResultReceived);

                        if (request == BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE) {
                            try {
                                googleAccount = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class);
                                onNextPressed(null);
                            } catch (ApiException e) {
                                FileLog.e(e);
                                ColgramLoginPayHelper.onGoogleSignInApiException(LoginActivity.this, e, false);
                            }
                        }
                    }
                }, NotificationCenter.onActivityResultReceived);

                GoogleSignInClient googleClient = GoogleSignIn.getClient(getContext(), new GoogleSignInOptions.Builder()
                        .requestIdToken(BuildVars.GOOGLE_AUTH_CLIENT_ID)
                        .requestEmail()
                        .build());
                googleClient.signOut().addOnCompleteListener(command -> {
                    if (getParentActivity() == null || getParentActivity().isFinishing()) {
                        return;
                    }
                    getParentActivity().startActivityForResult(googleClient.getSignInIntent(), BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE);
                });
            });""",
            """            FrameLayout bottomContainer = new FrameLayout(context);
            bottomContainer.addView(signInWithGoogleView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM | Gravity.LEFT, 0, 0, 0, 24));
            bottomContainer.addView(loginOrView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 16, Gravity.BOTTOM | Gravity.LEFT, 0, 0, 0, 70));
            loginOrView.setMeasureAfter(signInWithGoogleView);
            addView(bottomContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            VerticalPositionAutoAnimator.attach(bottomContainer);

            bottomContainer.setOnClickListener(view -> {
                NotificationCenter.getGlobalInstance().addObserver(new NotificationCenter.NotificationCenterDelegate() {
                    @Override
                    public void didReceivedNotification(int id, int account, Object... args) {
                        int request = (int) args[0];
                        int result = (int) args[1];
                        Intent data = (Intent) args[2];
                        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.onActivityResultReceived);

                        if (request == BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE) {
                            try {
                                googleAccount = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class);
                                onNextPressed(null);
                            } catch (ApiException e) {
                                FileLog.e(e);
                            }
                        }
                    }
                }, NotificationCenter.onActivityResultReceived);

                GoogleSignInClient googleClient = GoogleSignIn.getClient(getContext(), new GoogleSignInOptions.Builder()
                        .requestIdToken(BuildVars.GOOGLE_AUTH_CLIENT_ID)
                        .requestEmail()
                        .build());
                googleClient.signOut().addOnCompleteListener(command -> {
                    if (getParentActivity() == null || getParentActivity().isFinishing()) {
                        return;
                    }
                    getParentActivity().startActivityForResult(googleClient.getSignInIntent(), BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE);
                });
            });""",
        ],
        """            bottomContainer = new FrameLayout(context);
            bottomContainer.addView(signInWithGoogleView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM | Gravity.LEFT, 0, 0, 0, 24));
            bottomContainer.addView(loginOrView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 16, Gravity.BOTTOM | Gravity.LEFT, 0, 0, 0, 70));
            loginOrView.setMeasureAfter(signInWithGoogleView);
            addView(bottomContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            VerticalPositionAutoAnimator.attach(bottomContainer);

            bottomContainer.setOnClickListener(view -> {
                if (!ColgramLoginPayHelper.isOfficialGoogleSignInSupported()) {
                    return;
                }
                if (colgramGoogleDelegate != null) {
                    NotificationCenter.getGlobalInstance().removeObserver(colgramGoogleDelegate, NotificationCenter.onActivityResultReceived);
                }
                final NotificationCenter.NotificationCenterDelegate delegate = new NotificationCenter.NotificationCenterDelegate() {
                    @Override
                    public void didReceivedNotification(int id, int account, Object... args) {
                        if (args == null || args.length < 3 || !(args[0] instanceof Integer)) {
                            return;
                        }
                        int request = (int) args[0];
                        if (request != BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE) {
                            return;
                        }
                        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.onActivityResultReceived);
                        if (colgramGoogleDelegate == this) {
                            colgramGoogleDelegate = null;
                        }
                        Intent data = (Intent) args[2];
                        try {
                            googleAccount = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class);
                            onNextPressed(null);
                        } catch (ApiException e) {
                            FileLog.e(e);
                            ColgramLoginPayHelper.onGoogleSignInApiException(LoginActivity.this, e, false);
                        }
                    }
                };
                colgramGoogleDelegate = delegate;
                NotificationCenter.getGlobalInstance().addObserver(delegate, NotificationCenter.onActivityResultReceived);

                GoogleSignInClient googleClient = GoogleSignIn.getClient(getContext(), new GoogleSignInOptions.Builder()
                        .requestIdToken(BuildVars.GOOGLE_AUTH_CLIENT_ID)
                        .requestEmail()
                        .build());
                googleClient.signOut().addOnCompleteListener(command -> {
                    if (getParentActivity() == null || getParentActivity().isFinishing()) {
                        NotificationCenter.getGlobalInstance().removeObserver(delegate, NotificationCenter.onActivityResultReceived);
                        if (colgramGoogleDelegate == delegate) {
                            colgramGoogleDelegate = null;
                        }
                        return;
                    }
                    try {
                        getParentActivity().startActivityForResult(googleClient.getSignInIntent(), BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE);
                    } catch (Throwable t) {
                        NotificationCenter.getGlobalInstance().removeObserver(delegate, NotificationCenter.onActivityResultReceived);
                        if (colgramGoogleDelegate == delegate) {
                            colgramGoogleDelegate = null;
                        }
                        FileLog.e(t);
                    }
                });
            });""",
        "LoginActivitySetupEmail fix Google Sign-In observer leak and honor notice",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        @Override
        public void updateColors() {
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText6));
            emailField.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            subtitleView.setLinkTextColor(Theme.getColor(Theme.key_chat_messageLinkIn));
            signInWithGoogleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
            loginOrView.updateColors();

            emailOutlineView.invalidate();
        }"""
        ],
        """        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (colgramGoogleDelegate != null) {
                NotificationCenter.getGlobalInstance().removeObserver(colgramGoogleDelegate, NotificationCenter.onActivityResultReceived);
                colgramGoogleDelegate = null;
            }
        }

        @Override
        public void updateColors() {
            titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            subtitleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText6));
            emailField.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            subtitleView.setLinkTextColor(Theme.getColor(Theme.key_chat_messageLinkIn));
            signInWithGoogleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
            loginOrView.updateColors();

            emailOutlineView.invalidate();
        }""",
        "LoginActivitySetupEmail detach colgramGoogleDelegate on detach",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            int v = params.getBoolean("googleSignInAllowed") && PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices() ? VISIBLE : GONE;
            loginOrView.setVisibility(v);
            signInWithGoogleView.setVisibility(v);

            showKeyboard(emailField);"""
        ],
        """            int v = params.getBoolean("googleSignInAllowed")
                    && PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices()
                    && ColgramLoginPayHelper.isOfficialGoogleSignInSupported() ? VISIBLE : GONE;
            loginOrView.setVisibility(v);
            signInWithGoogleView.setVisibility(v);
            signInWithGoogleView.setEnabled(v == VISIBLE);
            signInWithGoogleView.setClickable(v == VISIBLE);
            if (bottomContainer != null) {
                bottomContainer.setVisibility(v);
                bottomContainer.setEnabled(v == VISIBLE);
                bottomContainer.setClickable(v == VISIBLE);
            }

            showKeyboard(emailField);""",
        "LoginActivitySetupEmail hide Google Sign-In UI on non-official packages",
    )

    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        private TextView wrongCodeView;
        private LoginOrView loginOrView;
        private RLottieImageView inboxImageView;"""
        ],
        """        private TextView wrongCodeView;
        private LoginOrView loginOrView;
        private FrameLayout bottomContainer;
        private FrameLayout colgramGoogleBottomContainer;
        private TextView colgramOpenMailView;
        private RLottieImageView inboxImageView;
        private NotificationCenter.NotificationCenterDelegate colgramGoogleDelegate;""",
        "LoginActivityEmailCodeView declare open-mail, container, and observer fields",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            addView(codeFieldContainer, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 42, Gravity.CENTER_HORIZONTAL, 0, setup ? 48 : 32, 0, 0));"""
        ],
        """            addView(codeFieldContainer, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 42, Gravity.CENTER_HORIZONTAL, 0, setup ? 48 : 32, 0, 0));

            colgramOpenMailView = new TextView(context);
            colgramOpenMailView.setGravity(Gravity.CENTER);
            colgramOpenMailView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            colgramOpenMailView.setTypeface(AndroidUtilities.bold());
            colgramOpenMailView.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(9), AndroidUtilities.dp(18), AndroidUtilities.dp(9));
            boolean ruEmail = LocaleController.getInstance().getCurrentLocaleInfo() != null
                    && "ru".equalsIgnoreCase(LocaleController.getInstance().getCurrentLocaleInfo().shortName);
            colgramOpenMailView.setText(ruEmail ? "Открыть почту" : "Open Mail");
            colgramOpenMailView.setOnClickListener(v -> {
                if (getParentActivity() == null) {
                    return;
                }
                try {
                    Intent emailIntent = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_EMAIL);
                    emailIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    getParentActivity().startActivity(emailIntent);
                } catch (Throwable ignored) {
                    boolean ruNow = LocaleController.getInstance().getCurrentLocaleInfo() != null
                            && "ru".equalsIgnoreCase(LocaleController.getInstance().getCurrentLocaleInfo().shortName);
                    ColgramUiKit.showNotice(LoginActivity.this, R.drawable.msg_info,
                            ruNow ? "Почтовое приложение не найдено" : "No email app found", false);
                }
            });
            addView(colgramOpenMailView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 12, 0, 0));""",
        "LoginActivityEmailCodeView add 1-tap Open Mail CTA",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            signInWithGoogleView.setOnClickListener(view -> {
                NotificationCenter.getGlobalInstance().addObserver(new NotificationCenter.NotificationCenterDelegate() {
                    @Override
                    public void didReceivedNotification(int id, int account, Object... args) {
                        int request = (int) args[0];
                        int result = (int) args[1];
                        Intent data = (Intent) args[2];
                        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.onActivityResultReceived);

                        if (request == BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE) {
                            try {
                                googleAccount = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class);
                                onNextPressed(null);
                            } catch (ApiException e) {
                                FileLog.e(e);
                                ColgramLoginPayHelper.onGoogleSignInApiException(LoginActivity.this, e, true);
                            }
                        }
                    }
                }, NotificationCenter.onActivityResultReceived);

                GoogleSignInClient googleClient = GoogleSignIn.getClient(getContext(), new GoogleSignInOptions.Builder()
                                .requestIdToken(BuildVars.GOOGLE_AUTH_CLIENT_ID)
                                .requestEmail()
                                .build());
                googleClient.signOut().addOnCompleteListener(command -> {
                    if (getParentActivity() == null) {
                        return;
                    }
                    getParentActivity().startActivityForResult(googleClient.getSignInIntent(), BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE);
                });
            });""",
            """            signInWithGoogleView.setOnClickListener(view -> {
                NotificationCenter.getGlobalInstance().addObserver(new NotificationCenter.NotificationCenterDelegate() {
                    @Override
                    public void didReceivedNotification(int id, int account, Object... args) {
                        int request = (int) args[0];
                        int result = (int) args[1];
                        Intent data = (Intent) args[2];
                        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.onActivityResultReceived);

                        if (request == BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE) {
                            try {
                                googleAccount = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class);
                                onNextPressed(null);
                            } catch (ApiException e) {
                                FileLog.e(e);
                            }
                        }
                    }
                }, NotificationCenter.onActivityResultReceived);

                GoogleSignInClient googleClient = GoogleSignIn.getClient(getContext(), new GoogleSignInOptions.Builder()
                                .requestIdToken(BuildVars.GOOGLE_AUTH_CLIENT_ID)
                                .requestEmail()
                                .build());
                googleClient.signOut().addOnCompleteListener(command -> {
                    if (getParentActivity() == null) {
                        return;
                    }
                    getParentActivity().startActivityForResult(googleClient.getSignInIntent(), BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE);
                });
            });""",
        ],
        """            signInWithGoogleView.setOnClickListener(view -> {
                if (!ColgramLoginPayHelper.isOfficialGoogleSignInSupported()) {
                    return;
                }
                if (colgramGoogleDelegate != null) {
                    NotificationCenter.getGlobalInstance().removeObserver(colgramGoogleDelegate, NotificationCenter.onActivityResultReceived);
                }
                final NotificationCenter.NotificationCenterDelegate delegate = new NotificationCenter.NotificationCenterDelegate() {
                    @Override
                    public void didReceivedNotification(int id, int account, Object... args) {
                        if (args == null || args.length < 3 || !(args[0] instanceof Integer)) {
                            return;
                        }
                        int request = (int) args[0];
                        if (request != BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE) {
                            return;
                        }
                        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.onActivityResultReceived);
                        if (colgramGoogleDelegate == this) {
                            colgramGoogleDelegate = null;
                        }
                        Intent data = (Intent) args[2];
                        try {
                            googleAccount = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class);
                            onNextPressed(null);
                        } catch (ApiException e) {
                            FileLog.e(e);
                            ColgramLoginPayHelper.onGoogleSignInApiException(LoginActivity.this, e, true);
                        }
                    }
                };
                colgramGoogleDelegate = delegate;
                NotificationCenter.getGlobalInstance().addObserver(delegate, NotificationCenter.onActivityResultReceived);

                GoogleSignInClient googleClient = GoogleSignIn.getClient(getContext(), new GoogleSignInOptions.Builder()
                                .requestIdToken(BuildVars.GOOGLE_AUTH_CLIENT_ID)
                                .requestEmail()
                                .build());
                googleClient.signOut().addOnCompleteListener(command -> {
                    if (getParentActivity() == null || getParentActivity().isFinishing()) {
                        NotificationCenter.getGlobalInstance().removeObserver(delegate, NotificationCenter.onActivityResultReceived);
                        if (colgramGoogleDelegate == delegate) {
                            colgramGoogleDelegate = null;
                        }
                        return;
                    }
                    try {
                        getParentActivity().startActivityForResult(googleClient.getSignInIntent(), BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE);
                    } catch (Throwable t) {
                        NotificationCenter.getGlobalInstance().removeObserver(delegate, NotificationCenter.onActivityResultReceived);
                        if (colgramGoogleDelegate == delegate) {
                            colgramGoogleDelegate = null;
                        }
                        FileLog.e(t);
                    }
                });
            });""",
        "LoginActivityEmailCodeView fix Google Sign-In observer leak and honor notice",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            FrameLayout bottomContainer = new FrameLayout(context);
            if (setup) {
                bottomContainer.addView(errorViewSwitcher, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM, 0, 0, 0, 32));
            } else {
                bottomContainer.addView(errorViewSwitcher, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
                bottomContainer.addView(cantAccessEmailFrameLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
                bottomContainer.addView(loginOrView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 16, Gravity.CENTER, 0, 0, 0, 16));
                bottomContainer.addView(signInWithGoogleView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM, 0, 0, 0, 16));
            }
            addView(bottomContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));"""
        ],
        """            bottomContainer = new FrameLayout(context);
            if (setup) {
                bottomContainer.addView(errorViewSwitcher, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM, 0, 0, 0, 32));
            } else {
                bottomContainer.addView(errorViewSwitcher, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
                bottomContainer.addView(cantAccessEmailFrameLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
                colgramGoogleBottomContainer = new FrameLayout(context);
                colgramGoogleBottomContainer.addView(loginOrView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 16, Gravity.CENTER, 0, 0, 0, 16));
                colgramGoogleBottomContainer.addView(signInWithGoogleView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM, 0, 0, 0, 16));
                bottomContainer.addView(colgramGoogleBottomContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            }
            addView(bottomContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));""",
        "LoginActivityEmailCodeView isolate Google Sign-In container inside bottomContainer",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            wrongCodeView.setTextColor(Theme.getColor(Theme.key_text_RedBold));

            codeFieldContainer.invalidate();"""
        ],
        """            wrongCodeView.setTextColor(Theme.getColor(Theme.key_text_RedBold));
            if (colgramOpenMailView != null) {
                ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
                colgramOpenMailView.setTextColor(pal.accentPrimary);
                ColgramMenuChrome.attachTactileFeedback(
                        colgramOpenMailView,
                        ColgramUiKit.PILL_RADIUS_DP,
                        ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x26 : 0x14),
                        ColgramUiKit.withAlpha(pal.accentPrimary, 0x48),
                        ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x36 : 0x22)
                );
            }

            codeFieldContainer.invalidate();""",
        "LoginActivityEmailCodeView.updateColors theme Open Mail pill",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            removeCallbacks(errorColorTimeout);
            removeCallbacks(resendCodeTimeout);
        }"""
        ],
        """        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            removeCallbacks(errorColorTimeout);
            removeCallbacks(resendCodeTimeout);
            if (colgramGoogleDelegate != null) {
                NotificationCenter.getGlobalInstance().removeObserver(colgramGoogleDelegate, NotificationCenter.onActivityResultReceived);
                colgramGoogleDelegate = null;
            }
        }""",
        "LoginActivityEmailCodeView detach colgramGoogleDelegate on detach",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            int v = params.getBoolean("googleSignInAllowed") && PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices() ? VISIBLE : GONE;
            loginOrView.setVisibility(v);
            signInWithGoogleView.setVisibility(v);

            showKeyboard(codeFieldContainer.codeField[0]);"""
        ],
        """            int v = params.getBoolean("googleSignInAllowed")
                    && PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices()
                    && ColgramLoginPayHelper.isOfficialGoogleSignInSupported() ? VISIBLE : GONE;
            loginOrView.setVisibility(v);
            signInWithGoogleView.setVisibility(v);
            signInWithGoogleView.setEnabled(v == VISIBLE);
            signInWithGoogleView.setClickable(v == VISIBLE);
            if (colgramGoogleBottomContainer != null) {
                colgramGoogleBottomContainer.setVisibility(v);
                colgramGoogleBottomContainer.setEnabled(v == VISIBLE);
                colgramGoogleBottomContainer.setClickable(v == VISIBLE);
            }

            showKeyboard(codeFieldContainer.codeField[0]);""",
        "LoginActivityEmailCodeView hide Google Sign-In UI on non-official packages",
    )


def _patch_payment_form_activity(repo_path: str, eol_patch_fn) -> None:
    pay_form = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "PaymentFormActivity.java"
    )
    # Preserve ColgramBrowserRoutes.applyToWebView(webView) verbatim (test_privacy_network_contracts.py:22)
    # and restore 3rd-party cookies for 3DS / checkout providers at both WebView setups.
    _patch_eol_variants(
        eol_patch_fn,
        pay_form,
        [
            """                if (Build.VERSION.SDK_INT >= 17) {
                    webView.addJavascriptInterface(new TelegramWebviewProxy(), "TelegramWebviewProxy");
                }
                ColgramBrowserRoutes.applyToWebView(webView);"""
        ],
        """                if (Build.VERSION.SDK_INT >= 17) {
                    webView.addJavascriptInterface(new TelegramWebviewProxy(), "TelegramWebviewProxy");
                }
                ColgramBrowserRoutes.applyToWebView(webView);
                ColgramBrowserRoutes.allowPaymentThirdPartyCookies(webView);""",
        "PaymentFormActivity primary WebView allow payment third-party cookies",
    )
    _patch_eol_variants(
        eol_patch_fn,
        pay_form,
        [
            """                    if (Build.VERSION.SDK_INT >= 21) {
                        webView.getSettings().setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
                        CookieManager cookieManager = CookieManager.getInstance();
                        cookieManager.setAcceptThirdPartyCookies(webView, true);
                    }

                    ColgramBrowserRoutes.applyToWebView(webView);"""
        ],
        """                    if (Build.VERSION.SDK_INT >= 21) {
                        webView.getSettings().setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
                        CookieManager cookieManager = CookieManager.getInstance();
                        cookieManager.setAcceptThirdPartyCookies(webView, true);
                    }

                    ColgramBrowserRoutes.applyToWebView(webView);
                    ColgramBrowserRoutes.allowPaymentThirdPartyCookies(webView);""",
        "PaymentFormActivity secondary WebView allow payment third-party cookies",
    )


def _patch_ru_strings(repo_path: str, eol_patch_fn) -> None:
    ru_strings = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "res", "values-ru", "strings.xml"
    )
    if os.path.exists(ru_strings):
        with open(ru_strings, "r", encoding="utf-8", errors="ignore") as f:
            norm = f.read().replace("\r\n", "\n")
        if 'name="SMSFeeTitle"' in norm:
            eol_patch_fn(ru_strings, _SMS_FEE_RU_STRINGS, _SMS_FEE_RU_STRINGS, "values-ru/strings.xml add 15 SMSFee RU strings")
            return
        if "    <!--signup view-->" in norm:
            eol_patch_fn(
                ru_strings,
                "    <!--signup view-->",
                _SMS_FEE_RU_STRINGS + "\n    <!--signup view-->",
                "values-ru/strings.xml add 15 SMSFee RU strings",
            )
            return
    eol_patch_fn(
        ru_strings,
        "</resources>",
        _SMS_FEE_RU_STRINGS + "\n</resources>",
        "values-ru/strings.xml add 15 SMSFee RU strings",
    )


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    """Apply all Track C signup hardening patches cleanly and 2-pass idempotently."""
    _patch_login_activity(repo_path, eol_patch_fn)
    _patch_payment_form_activity(repo_path, eol_patch_fn)
    _patch_ru_strings(repo_path, eol_patch_fn)

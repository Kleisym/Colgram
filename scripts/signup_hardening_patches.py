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

    # 1. Restore allow_missed_call (no permission prompt) & stop advertising false allow_app_hash.
    #    Preserves LoginActivity.java:3252 and the bypass_bg_patches allow_app_hash/allow_firebase line verbatim.
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            if (forceDisableSafetyNet || TextUtils.isEmpty(BuildVars.SAFETYNET_KEY)) {
                settings.allow_firebase = false;
            }"""
        ],
        """            if (forceDisableSafetyNet || TextUtils.isEmpty(BuildVars.SAFETYNET_KEY)) {
                settings.allow_firebase = false;
            }
            // colgram-cg18-code-settings
            settings.allow_missed_call = AndroidUtilities.isSimAvailable();
            settings.allow_app_hash = false;""",
        "LoginActivity.java restore allow_missed_call and disable dishonest allow_app_hash",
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
                } else {"""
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
            addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.FILL_HORIZONTAL, 0, 16, 0, 16));"""
        ],
        """            TextView textView = new TextView(context);
            titleTextView = textView;
            textView.setText(getString(R.string.SMSFeeTitle));
            textView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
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
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.emojiLoaded);
        }""",
            """        public void refreshColgramEgressBanner() {
            ColgramLoginPayHelper.updatePhoneEgressBanner(colgramEgressBanner);
        }

        @Override
        public void onShow() {
            super.onShow();
            refreshColgramEgressBanner();
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.emojiLoaded);
            refreshColgramEgressBanner();
        }""",
        ],
        """        public void refreshColgramEgressBanner() {
            ColgramLoginPayHelper.updatePhoneEgressBanner(colgramEgressBanner);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.emojiLoaded);
            refreshColgramEgressBanner();
        }""",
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

    # 6. Fix Sign in with Google silent ApiException swallow in SetupEmail & EmailCodeView.
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                        if (request == BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE) {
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
                    if (getParentActivity() == null || getParentActivity().isFinishing()) {"""
        ],
        """                        if (request == BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE) {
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
                    if (getParentActivity() == null || getParentActivity().isFinishing()) {""",
        "LoginActivitySetupEmail show honest notice on Google Sign-In ApiException",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                        if (request == BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE) {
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
                    if (getParentActivity() == null) {"""
        ],
        """                        if (request == BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE) {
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
                    if (getParentActivity() == null) {""",
        "LoginActivityEmailCodeView show honest notice on Google Sign-In ApiException",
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

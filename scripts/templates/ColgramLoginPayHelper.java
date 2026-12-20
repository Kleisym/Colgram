package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PorterDuff;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.gms.common.api.ApiException;

import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramDohResolver;
import org.colgram.core.ColgramDpiBypass;
import org.colgram.core.ColgramProxyManager;
import org.colgram.core.ColgramQrAuthPolicy;
import org.colgram.core.ColgramSessionHygiene;
import org.colgram.core.ColgramWarpTunnel;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.LayoutHelper;

/**
 * ColgramLoginPayHelper — Honest pre-login egress guidance, LoginPayView escape hatches,
 * official-package Google Sign-In gating, and live-vs-restart Cloak feedback.
 *
 * Strictly zero AI module references and no Android Toast popups so all
 * build variants compile identically.
 */
public final class ColgramLoginPayHelper {

    private static final String TAG_PAY_CARD = "colgram_pay_escape_card";
    private static final String TAG_EGRESS_BANNER = "colgram_phone_egress_banner";

    private static final class PayCardRefs {
        final LoginActivity activity;
        final Runnable onStateChanged;
        final TextView titleView;
        final TextView subtitleView;
        final TextView routeTitleView;
        final TextView routeSubView;
        final TextView cloakTitleView;
        final TextView cloakSubView;
        final LinearLayout card;

        PayCardRefs(
                LoginActivity activity,
                Runnable onStateChanged,
                LinearLayout card,
                TextView titleView,
                TextView subtitleView,
                TextView routeTitleView,
                TextView routeSubView,
                TextView cloakTitleView,
                TextView cloakSubView) {
            this.activity = activity;
            this.onStateChanged = onStateChanged;
            this.card = card;
            this.titleView = titleView;
            this.subtitleView = subtitleView;
            this.routeTitleView = routeTitleView;
            this.routeSubView = routeSubView;
            this.cloakTitleView = cloakTitleView;
            this.cloakSubView = cloakSubView;
        }
    }

    private static final class EgressBannerRefs {
        final TextView titleView;
        final TextView subtitleView;
        final TextView actionView;
        final LinearLayout container;

        EgressBannerRefs(LinearLayout container, TextView titleView, TextView subtitleView, TextView actionView) {
            this.container = container;
            this.titleView = titleView;
            this.subtitleView = subtitleView;
            this.actionView = actionView;
        }
    }

    private ColgramLoginPayHelper() {
    }

    private static boolean isRu() {
        LocaleController.LocaleInfo info = LocaleController.getInstance().getCurrentLocaleInfo();
        return info != null && "ru".equalsIgnoreCase(info.shortName);
    }

    /**
     * Google Sign-In OAuth client ID is bound to official Telegram's package + signing key.
     * Sideloaded / fork packages always fail with DEVELOPER_ERROR (10).
     */
    public static boolean isOfficialGoogleSignInSupported() {
        try {
            Context appCtx = ApplicationLoader.applicationContext;
            String pkg = appCtx != null ? appCtx.getPackageName() : "";
            return ColgramQrAuthPolicy.isOfficialGoogleSignInPackage(pkg);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Returns true when current pre-login traffic egresses via WARP, remote user proxy, or unbypassed L3 relay. */
    public static boolean isForeignProxyEgressActive() {
        boolean localDpiEnabled = ColgramConfig.isDpiBypassEnabled();
        boolean localDpiBound = ColgramDpiBypass.isBound();
        ColgramSessionHygiene.EgressMode mode = ColgramSessionHygiene.getActiveEgressMode();

        boolean remoteUserProxyEnabled = false;
        SharedConfig.ProxyInfo activeProxy = SharedConfig.currentProxy;
        if (activeProxy != null) {
            if (SharedConfig.isProxyEnabled() && activeProxy.settings != null) {
                String addr = activeProxy.settings.getAddress();
                if (!TextUtils.isEmpty(addr) && !ColgramDohResolver.isLoopbackHost(addr)) {
                    remoteUserProxyEnabled = true;
                }
            }
        } else {
            try {
                Context appCtx = ApplicationLoader.applicationContext;
                if (appCtx != null) {
                    SharedPreferences prefs = appCtx.getSharedPreferences("mainconfig", Activity.MODE_PRIVATE);
                    boolean proxyEnabled = prefs.getBoolean("proxy_enabled", false);
                    String proxyIp = prefs.getString("proxy_ip", "");
                    if (proxyEnabled && !TextUtils.isEmpty(proxyIp)
                            && !ColgramDohResolver.isLoopbackHost(proxyIp)
                            && !localDpiBound) {
                        remoteUserProxyEnabled = true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        return ColgramQrAuthPolicy.shouldShowForeignEgressWarning(
                localDpiEnabled,
                localDpiBound,
                ColgramConfig.isWarpEnabled() || mode == ColgramSessionHygiene.EgressMode.WARP_VPN,
                remoteUserProxyEnabled,
                mode == ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY
                        || ColgramDpiBypass.isL3RelayCascadeActive()
        );
    }

    private static String describeForeignEgress(boolean ru) {
        ColgramSessionHygiene.EgressMode mode = ColgramSessionHygiene.getActiveEgressMode();
        if (mode == ColgramSessionHygiene.EgressMode.WARP_VPN || ColgramConfig.isWarpEnabled()) {
            return ru ? "Внимание: включён WARP VPN" : "Warning: WARP VPN is active";
        }
        boolean localBypassActive = ColgramConfig.isDpiBypassEnabled() && ColgramDpiBypass.isBound();
        if (!localBypassActive
                && (mode == ColgramSessionHygiene.EgressMode.PINNED_L3_RELAY
                        || ColgramDpiBypass.isL3RelayCascadeActive())) {
            return ru ? "Внимание: трафик идёт через L3-релей" : "Warning: routed via public L3 relay";
        }
        return ru ? "Внимание: активен публичный/внешний прокси" : "Warning: public/external proxy is active";
    }

    /** Creates the non-blocking foreign-proxy warning banner mounted inside PhoneView with 1-tap local DPI switch. */
    public static View createPhoneEgressBanner(final LoginActivity activity) {
        final Context ctx = activity.getParentActivity() != null ? activity.getParentActivity() : activity.getContext();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();

        LinearLayout container = new LinearLayout(ctx);
        container.setTag(TAG_EGRESS_BANNER);
        container.setOrientation(LinearLayout.HORIZONTAL);
        container.setGravity(Gravity.CENTER_VERTICAL);
        container.setPadding(ColgramUiKit.dp(12), ColgramUiKit.dp(10), ColgramUiKit.dp(12), ColgramUiKit.dp(10));

        FrameLayout badge = ColgramUiKit.makeIconBadge(
                ctx,
                R.drawable.msg_warning,
                pal.semanticAmber,
                ColgramUiKit.withAlpha(pal.semanticAmber, pal.dark ? 0x26 : 0x16),
                ColgramUiKit.withAlpha(pal.semanticAmber, 0x48)
        );
        container.addView(badge, LayoutHelper.createLinear(
                ColgramUiKit.ICON_BADGE_SIZE_DP,
                ColgramUiKit.ICON_BADGE_SIZE_DP,
                Gravity.CENTER_VERTICAL,
                0, 0, 10, 0
        ));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);

        TextView titleView = new TextView(ctx);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView subtitleView = new TextView(ctx);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        subtitleView.setLineSpacing(ColgramUiKit.dp(1.5f), 1.0f);
        texts.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        container.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        TextView actionView = ColgramUiKit.makePillChip(
                ctx,
                isRu() ? "Локальный DPI" : "Local DPI",
                ColgramUiKit.withAlpha(pal.semanticAmber, pal.dark ? 0x2A : 0x18),
                pal.semanticAmber,
                ColgramUiKit.withAlpha(pal.semanticAmber, 0x55)
        );
        actionView.setPadding(ColgramUiKit.dp(10), ColgramUiKit.dp(6), ColgramUiKit.dp(10), ColgramUiKit.dp(6));
        container.addView(actionView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

        container.setTag(R.id.object_tag, new EgressBannerRefs(container, titleView, subtitleView, actionView));
        container.setOnClickListener(v -> openProxySettings(activity));
        actionView.setOnClickListener(v -> switchToLocalDpiDirect(activity, container));
        updatePhoneEgressBanner(container);
        return container;
    }

    /** Switches away from PINNED_L3_RELAY / public proxy / WARP to local DPI direct in 1 tap. */
    private static void switchToLocalDpiDirect(final LoginActivity activity, final View bannerView) {
        final Context appCtx = ApplicationLoader.applicationContext != null
                ? ApplicationLoader.applicationContext
                : (activity != null ? activity.getParentActivity() : null);

        ColgramConfig.setDpiBypassEnabled(true);

        if (ColgramConfig.isWarpEnabled()) {
            ColgramConfig.setWarpEnabled(false);
            ColgramWarpTunnel.cancelPendingStart();
            if (appCtx != null) {
                Utilities.globalQueue.postRunnable(() -> {
                    try {
                        ColgramWarpTunnel.bringDown(appCtx);
                    } catch (Throwable ignored) {}
                });
            }
        }

        ColgramSessionHygiene.resetEgressForNetworkChange(System.currentTimeMillis());

        try {
            ColgramProxyManager.onStockProxyToggle(false);
        } catch (Throwable ignored) {}

        try {
            if (ColgramDpiBypass.isL3RelayCascadeActive()) {
                ColgramDpiBypass.resetL3WhitelistCache();
                ColgramDpiBypass.closeAllActiveSessions();
            }
            if (appCtx != null) {
                ColgramProxyManager.ensureLocalBaseRoute(appCtx);
            }
            ColgramProxyManager.notifyProxySettingsChanged();
        } catch (Throwable ignored) {}

        try {
            int acct = activity != null ? activity.getCurrentAccount() : UserConfig.selectedAccount;
            ConnectionsManager.getInstance(acct).checkConnection();
        } catch (Throwable ignored) {}

        updatePhoneEgressBanner(bannerView);
        boolean ru = isRu();
        ColgramUiKit.showNotice(
                activity,
                R.drawable.msg_check_s,
                ru ? "Включён локальный DPI-маршрут" : "Switched to local DPI direct route",
                false
        );
    }

    /** Refreshes PhoneView's foreign-proxy banner visibility and theme colors. */
    public static void updatePhoneEgressBanner(View bannerView) {
        if (bannerView == null) return;
        Object tag = bannerView.getTag(R.id.object_tag);
        if (!(tag instanceof EgressBannerRefs)) return;
        EgressBannerRefs refs = (EgressBannerRefs) tag;

        if (!isForeignProxyEgressActive()) {
            refs.container.setVisibility(View.GONE);
            return;
        }
        refs.container.setVisibility(View.VISIBLE);

        boolean ru = isRu();
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        int fill = ColgramUiKit.withAlpha(pal.semanticAmber, pal.dark ? 0x1A : 0x10);
        int stroke = ColgramUiKit.withAlpha(pal.semanticAmber, pal.dark ? 0x52 : 0x3D);
        int ripple = ColgramUiKit.withAlpha(pal.semanticAmber, pal.dark ? 0x2A : 0x18);
        ColgramMenuChrome.attachTactileFeedback(refs.container, ColgramUiKit.INNER_CARD_RADIUS_DP, fill, stroke, ripple);

        refs.titleView.setText(describeForeignEgress(ru));
        refs.titleView.setTextColor(pal.textPrimary);
        refs.subtitleView.setText(ru
                ? "Зарубежный IP до auth.sendCode вызывает плату за SMS (SMS Fee) и антифрод. Нажмите «Локальный DPI» для прямого обхода."
                : "Foreign IP before auth.sendCode triggers SMS Fee and anti-fraud. Tap 'Local DPI' to switch to local direct bypass.");
        refs.subtitleView.setTextColor(pal.textSecondary);
        refs.actionView.setText(ru ? "Локальный DPI" : "Local DPI");
        refs.actionView.setTextColor(pal.semanticAmber);
        ColgramMenuChrome.attachTactileFeedback(
                refs.actionView,
                ColgramUiKit.PILL_RADIUS_DP,
                ColgramUiKit.withAlpha(pal.semanticAmber, pal.dark ? 0x2A : 0x18),
                ColgramUiKit.withAlpha(pal.semanticAmber, 0x55),
                ColgramUiKit.withAlpha(pal.semanticAmber, pal.dark ? 0x44 : 0x2A)
        );
    }

    /** Builds the honest escape-hatch card with 4 1-tap actions on LoginPayView (VIEW_PAY). */
    public static View createPayEscapeHatchCard(
            final LoginActivity activity,
            final int currentAccount,
            final Runnable onStateChanged) {
        final Context ctx = activity.getParentActivity() != null ? activity.getParentActivity() : activity.getContext();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();

        LinearLayout card = ColgramUiKit.makeCard(ctx, pal, true);
        card.setTag(TAG_PAY_CARD);

        LinearLayout headerRow = new LinearLayout(ctx);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout headerBadge = ColgramUiKit.makeIconBadge(
                ctx,
                R.drawable.outline_shield_check,
                pal.accentPrimary,
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x26 : 0x16),
                ColgramUiKit.withAlpha(pal.accentPrimary, 0x45)
        );
        headerRow.addView(headerBadge, LayoutHelper.createLinear(
                ColgramUiKit.ICON_BADGE_SIZE_DP,
                ColgramUiKit.ICON_BADGE_SIZE_DP,
                Gravity.CENTER_VERTICAL,
                0, 0, 10, 0
        ));

        TextView titleView = new TextView(ctx);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        titleView.setTypeface(AndroidUtilities.bold());
        headerRow.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        card.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        TextView subtitleView = new TextView(ctx);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        subtitleView.setLineSpacing(ColgramUiKit.dp(2f), 1.0f);
        card.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        // Action 1: QR Login
        ActionRowRefs qrRefs = addEscapeActionRow(
                ctx, pal, card,
                R.drawable.msg_qrcode,
                pal.accentPrimary,
                isRu() ? "Войти по QR-коду" : "Log in via QR code",
                isRu() ? "Быстрый вход без SMS, если аккаунт уже есть" : "Instant login without SMS for existing accounts",
                true,
                v -> ColgramQRLoginBottomSheet.show(activity, currentAccount)
        );
        qrRefs.row.setTag("colgram_pay_qr_login");

        // Action 2: New account without subscription (honest official TG -> free in-app code guide)
        ActionRowRefs newAccRefs = addEscapeActionRow(
                ctx, pal, card,
                R.drawable.msg_add,
                pal.semanticCyan,
                isRu() ? "Новый аккаунт без подписки" : "New account without Premium",
                isRu() ? "Пошагово: как получить код в чат бесплатно" : "Step-by-step: get code inside Telegram for free",
                true,
                v -> showNewAccountWithoutPremiumSheet(activity, currentAccount)
        );
        newAccRefs.row.setTag("colgram_pay_new_account_guide");

        // Action 3: Change route / disable proxy
        ActionRowRefs routeRefs = addEscapeActionRow(
                ctx, pal, card,
                R.drawable.msg_link2,
                pal.semanticAmber,
                isRu() ? "Сменить маршрут / выкл. прокси" : "Change route / disable proxy",
                "",
                true,
                v -> handleRouteAction(activity)
        );
        routeRefs.row.setTag("colgram_pay_change_route");

        // Action 4: Temporarily disable Cloak
        ActionRowRefs cloakRefs = addEscapeActionRow(
                ctx, pal, card,
                R.drawable.msg_secret,
                pal.accentSecondary,
                isRu() ? "Временно отключить Cloak" : "Temporarily disable Cloak",
                "",
                false,
                v -> handleDisableCloakAction(activity, onStateChanged)
        );
        cloakRefs.row.setTag("colgram_pay_disable_cloak");

        card.setTag(R.id.object_tag, new PayCardRefs(
                activity, onStateChanged, card,
                titleView, subtitleView,
                routeRefs.title, routeRefs.subtitle,
                cloakRefs.title, cloakRefs.subtitle
        ));
        updatePayEscapeHatchCard(card);
        return card;
    }

    /** Refreshes dynamic state labels and theme palette inside the LoginPayView escape-hatch card. */
    public static void updatePayEscapeHatchCard(View cardView) {
        if (cardView == null) return;
        Object tag = cardView.getTag(R.id.object_tag);
        if (!(tag instanceof PayCardRefs)) return;
        PayCardRefs refs = (PayCardRefs) tag;

        boolean ru = isRu();
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        refs.card.setBackground(ColgramUiKit.makeRoundedBg(
                pal.cardElevated,
                ColgramUiKit.CARD_RADIUS_DP,
                pal.borderSubtle,
                1f
        ));
        refs.titleView.setText(ru ? "Альтернативные способы входа" : "Alternative sign-in options");
        refs.titleView.setTextColor(pal.textPrimary);
        refs.subtitleView.setText(ru
                ? "Сервер Telegram запрашивает Play Integrity или плату за SMS для новых номеров (+7 и др.) на сторонних APK и зарубежных прокси."
                : "Telegram's server requires Play Integrity or SMS Fee for new signups on third-party APKs or foreign proxy IPs.");
        refs.subtitleView.setTextColor(pal.textSecondary);

        boolean foreignEgress = isForeignProxyEgressActive();
        refs.routeTitleView.setText(ru ? "Сменить маршрут / выкл. прокси" : "Change route / disable proxy");
        if (foreignEgress) {
            refs.routeSubView.setText(ru
                    ? describeForeignEgress(true) + " — внешний IP усиливает запрос SMS Fee"
                    : describeForeignEgress(false) + " — foreign IP increases SMS-Fee risk");
        } else {
            refs.routeSubView.setText(ru
                    ? "Сейчас локальный маршрут; открыть настройки прокси"
                    : "Local egress active; open proxy & route settings");
        }

        boolean cloakOrAnon = ColgramConfig.isCloakEnabled() || ColgramConfig.isMaxAnonymityEnabled();
        boolean restartPending = ConnectionsManager.colgramIsDeviceIdentityRestartPending();
        refs.cloakTitleView.setText(ru ? "Временно отключить Cloak" : "Temporarily disable Cloak");
        if (cloakOrAnon) {
            refs.cloakSubView.setText(ru
                    ? "Отключить маскировку модели и повторить вход с реальным устройством"
                    : "Disable device masking and retry with real device identity");
        } else if (restartPending) {
            refs.cloakSubView.setText(ru
                    ? "Cloak отключён — требуется перезапуск приложения для применения"
                    : "Cloak disabled — restart app to apply real device identity");
        } else {
            refs.cloakSubView.setText(ru
                    ? "Cloak уже отключён — используется реальное устройство"
                    : "Cloak is already OFF — real device identity active");
        }
    }

    /** Shows honest explanation when Google Sign-In fails on sideloaded builds. */
    public static void onGoogleSignInApiException(BaseFragment fragment, ApiException error, boolean isCodeScreen) {
        if (fragment == null) return;
        Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;

        boolean ru = isRu();
        int statusCode = error != null ? error.getStatusCode() : -1;
        // 12501 = GoogleSignInStatusCodes.SIGN_IN_CANCELLED
        if (statusCode == 12501) {
            ColgramUiKit.showNotice(
                    fragment,
                    R.drawable.msg_info,
                    ru
                            ? (isCodeScreen
                                    ? "Вход через Google отменён — введите код из письма вручную"
                                    : "Вход через Google отменён — введите почту вручную")
                            : (isCodeScreen
                                    ? "Google Sign-In cancelled — enter the email code manually"
                                    : "Google Sign-In cancelled — enter your email manually"),
                    false
            );
            return;
        }

        String title = ru ? "Вход через Google недоступен" : "Google Sign-In unavailable";
        String body;
        if (ru) {
            body = "Кнопка «Войти через Google» криптографически привязана к пакету и подписи официального Telegram (код ответа: "
                    + statusCode + ").\n\n"
                    + (isCodeScreen
                            ? "Введите код подтверждения из письма вручную в поле выше — подтверждение по почте работает полностью."
                            : "Введите адрес электронной почты вручную в поле выше — подтверждение по email работает полностью.");
        } else {
            body = "Sign in with Google is cryptographically bound to official Telegram's package signature (status: "
                    + statusCode + ").\n\n"
                    + (isCodeScreen
                            ? "Enter the verification code from your inbox manually above — manual email verification works normally."
                            : "Enter your email address manually above — email verification works normally.");
        }
        String primaryText = ru
                ? (isCodeScreen ? "Ввести код вручную" : "Ввести почту вручную")
                : (isCodeScreen ? "Enter code manually" : "Enter email manually");
        ColgramUiKit.showInfoSheet(
                act,
                fragment.getResourceProvider(),
                R.drawable.msg_info,
                title,
                body,
                primaryText,
                null,
                null,
                null,
                false
        );
    }

    private static void showNewAccountWithoutPremiumSheet(final LoginActivity activity, final int currentAccount) {
        Activity act = activity.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        boolean ru = isRu();
        String title = ru ? "Новый аккаунт без подписки" : "New account without Premium";
        String body = ru
                ? "Telegram не позволяет сторонним APK бесплатно запрашивать SMS на новый номер без Play Integrity.\n\n"
                        + "Как войти бесплатно без подписки:\n"
                        + "1. Установите официальный Telegram из Google Play или RuStore и один раз зарегистрируйте номер там.\n"
                        + "2. Затем вернитесь в Colgram и введите этот же номер — код придёт прямо внутри чата Telegram бесплатно, без SMS и покупки Premium."
                : "Telegram restricts free registration SMS on third-party APKs without official Play Integrity.\n\n"
                        + "How to sign up without paying:\n"
                        + "1. Install official Telegram from Google Play / store and complete initial registration once.\n"
                        + "2. Return to Colgram and enter the same number — the login code will arrive inside Telegram chat for free.";
        ColgramUiKit.showInfoSheet(
                act,
                activity.getResourceProvider(),
                R.drawable.msg_info,
                title,
                body,
                ru ? "Назад к вводу номера" : "Back to phone input",
                () -> activity.onBackPressed(true),
                ru ? "Войти по QR" : "QR Log in",
                () -> ColgramQRLoginBottomSheet.show(activity, currentAccount),
                false
        );
    }

    private static void handleRouteAction(final LoginActivity activity) {
        Activity act = activity.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            openProxySettings(activity);
            return;
        }
        if (!isForeignProxyEgressActive()) {
            openProxySettings(activity);
            return;
        }
        boolean ru = isRu();
        ColgramUiKit.showConfirmSheet(
                act,
                activity.getResourceProvider(),
                R.drawable.msg_warning,
                ru ? "Активен внешний маршрут" : "Foreign egress active",
                ru
                        ? describeForeignEgress(true) + ". Зарубежные прокси и публичные L3-релеи резко повышают вероятность требования SMS Fee или блокировки при регистрации +7.\n\nРекомендуется переключиться на локальный обход / прямое подключение."
                        : describeForeignEgress(false) + ". Foreign proxies and public L3 relays increase SMS-Fee and anti-fraud triggers on new signups.\n\nSwitch to local bypass / direct connection in Proxy Settings.",
                ru ? "Настройки маршрута" : "Route settings",
                false,
                () -> openProxySettings(activity),
                LocaleController.getString(R.string.Cancel),
                null
        );
    }

    private static void handleDisableCloakAction(final LoginActivity activity, final Runnable onStateChanged) {
        boolean ru = isRu();
        boolean cloakOrAnon = ColgramConfig.isCloakEnabled() || ColgramConfig.isMaxAnonymityEnabled();
        boolean restartAlreadyPending = ConnectionsManager.colgramIsDeviceIdentityRestartPending();
        if (!cloakOrAnon && !restartAlreadyPending) {
            ColgramUiKit.showNotice(
                    activity,
                    R.drawable.msg_secret,
                    ru ? "Cloak уже выключен — повторите запрос кода" : "Cloak is already OFF — retry sending code",
                    false
            );
            activity.onBackPressed(true);
            return;
        }
        if (ColgramConfig.isMaxAnonymityEnabled()) {
            boolean prevGhostRead = ColgramConfig.isGhostReadEnabled();
            boolean prevGhostTyping = ColgramConfig.isGhostTypingEnabled();
            boolean prevGhostOnline = ColgramConfig.isGhostOnlineEnabled();
            boolean prevStealthStories = ColgramConfig.isStealthStoriesEnabled();
            ColgramConfig.setMaxAnonymityEnabled(false);
            if (prevGhostRead) ColgramConfig.setGhostReadEnabled(true);
            if (prevGhostTyping) ColgramConfig.setGhostTypingEnabled(true);
            if (prevGhostOnline) ColgramConfig.setGhostOnlineEnabled(true);
            if (prevStealthStories) ColgramConfig.setStealthStoriesEnabled(true);
        }
        if (ColgramConfig.isCloakEnabled()) {
            ColgramConfig.setCloakEnabled(false);
        }
        boolean appliedLive = ConnectionsManager.colgramReloadDeviceIdentity();
        if (onStateChanged != null) {
            try {
                onStateChanged.run();
            } catch (Throwable ignored) {
            }
        }
        if (!appliedLive || ConnectionsManager.colgramIsDeviceIdentityRestartPending()) {
            Activity act = activity != null ? activity.getParentActivity() : null;
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                ColgramUiKit.showConfirmSheet(
                        act,
                        activity.getResourceProvider(),
                        R.drawable.msg_secret,
                        ru ? "Нужен перезапуск для применения" : "Restart required to apply",
                        ru
                                ? "Встроенная библиотека не может изменить device_model на лету. Перезапустите Colgram, чтобы initConnection отправил реальное устройство до входа."
                                : "Prebuilt native library cannot reload device_model live. Restart Colgram so initConnection sends your real device identity before sign-in.",
                        ru ? "Перезапустить и применить" : "Restart & Apply",
                        false,
                        () -> restartApplicationCleanly(act),
                        LocaleController.getString(R.string.Cancel),
                        null
                );
            } else {
                ColgramUiKit.showNotice(
                        activity,
                        R.drawable.msg_secret,
                        ru ? "Cloak выключен — перезапустите Colgram" : "Cloak disabled — restart Colgram to apply",
                        false
                );
            }
            return;
        }
        ColgramUiKit.showNotice(
                activity,
                R.drawable.msg_secret,
                ru ? "Cloak временно отключён — повторите ввод номера" : "Cloak temporarily disabled — retry phone entry",
                false
        );
        activity.onBackPressed(true);
    }

    private static void restartApplicationCleanly(Activity activity) {
        if (activity == null) {
            return;
        }
        try {
            Intent launchIntent = activity.getPackageManager().getLaunchIntentForPackage(activity.getPackageName());
            if (launchIntent != null && launchIntent.getComponent() != null) {
                Intent restart = Intent.makeRestartActivityTask(launchIntent.getComponent());
                restart.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                activity.startActivity(restart);
            }
        } catch (Throwable ignored) {}
        try {
            activity.finishAffinity();
        } catch (Throwable ignored) {}
        try {
            android.os.Process.killProcess(android.os.Process.myPid());
        } catch (Throwable ignored) {}
    }

    private static void openProxySettings(LoginActivity activity) {
        if (activity == null) return;
        try {
            ColgramProxyManager.populateSharedConfigProxies();
        } catch (Throwable ignored) {
        }
        activity.presentFragment(new ProxyListActivity());
    }

    private static final class ActionRowRefs {
        final LinearLayout row;
        final TextView title;
        final TextView subtitle;

        ActionRowRefs(LinearLayout row, TextView title, TextView subtitle) {
            this.row = row;
            this.title = title;
            this.subtitle = subtitle;
        }
    }

    private static ActionRowRefs addEscapeActionRow(
            Context ctx,
            ColgramAeroStyler.Palette pal,
            LinearLayout parent,
            int iconRes,
            int accentColor,
            String title,
            String subtitle,
            boolean addBottomGap,
            View.OnClickListener listener) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ColgramUiKit.dp(12), ColgramUiKit.dp(10), ColgramUiKit.dp(12), ColgramUiKit.dp(10));
        ColgramMenuChrome.attachTactileFeedback(
                row,
                ColgramUiKit.INNER_CARD_RADIUS_DP,
                pal.cardSurface,
                pal.borderSubtle,
                ColgramUiKit.withAlpha(accentColor, pal.dark ? 0x26 : 0x16)
        );

        FrameLayout badge = ColgramUiKit.makeIconBadge(
                ctx,
                iconRes,
                accentColor,
                ColgramUiKit.withAlpha(accentColor, pal.dark ? 0x24 : 0x14),
                ColgramUiKit.withAlpha(accentColor, 0x3D)
        );
        row.addView(badge, LayoutHelper.createLinear(
                ColgramUiKit.ICON_BADGE_SIZE_DP,
                ColgramUiKit.ICON_BADGE_SIZE_DP,
                Gravity.CENTER_VERTICAL,
                0, 0, 10, 0
        ));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);

        TextView tvTitle = new TextView(ctx);
        tvTitle.setText(title);
        tvTitle.setTextColor(pal.textPrimary);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        tvTitle.setTypeface(AndroidUtilities.bold());
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(tvTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView tvSub = new TextView(ctx);
        tvSub.setText(subtitle);
        tvSub.setTextColor(pal.textSecondary);
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        tvSub.setLineSpacing(ColgramUiKit.dp(1.5f), 1.0f);
        texts.addView(tvSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1.5f, 0, 0));

        row.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));

        ImageView arrow = new ImageView(ctx);
        arrow.setImageResource(R.drawable.msg_arrowright);
        arrow.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        arrow.setColorFilter(pal.textSecondary, PorterDuff.Mode.SRC_IN);
        row.addView(arrow, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL));

        row.setOnClickListener(listener);
        parent.addView(row, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT,
                LayoutHelper.WRAP_CONTENT,
                0, 0, 0, addBottomGap ? 8 : 0
        ));
        return new ActionRowRefs(row, tvTitle, tvSub);
    }
}

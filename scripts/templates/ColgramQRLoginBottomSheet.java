package org.telegram.ui;

import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.PorterDuff;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.zxing.EncodeHintType;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import org.colgram.core.ColgramQrAuthPolicy;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.TelegramQRCodeWriter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;

/**
 * ColgramQRLoginBottomSheet — Native Telegram QR Code Login
 *
 * Implements MTProto auth.exportLoginToken / updateLoginToken / importLoginToken flow
 * with server-expiry countdown, short same-token rotation, explicit cross-DC migration,
 * bounded request watchdog, and connection/proxy recovery (no polling storm).
 */
public class ColgramQRLoginBottomSheet {

    private static final long MANUAL_CHECK_DEBOUNCE_MS = 3000L;
    private static final long COUNTDOWN_TICK_MS = 1000L;

    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static ColgramQRLoginBottomSheet activeInstance = null;

    private final LoginActivity activity;
    private final int currentAccount;
    private final BottomSheet bottomSheet;
    private final ImageView qrImageView;
    private final RadialProgressView progressView;
    private final TextView statusText;
    private final TextView countdownView;
    private final ColgramAeroStyler.Palette palette;
    private final boolean isRu;
    private final ArrayList<Integer> activeRequestIds = new ArrayList<>();

    private Runnable refreshRunnable = null;
    private Runnable countdownRunnable = null;
    private Runnable watchdogRunnable = null;
    private boolean isDismissed = false;
    private boolean scanInFlight = false;
    private boolean exportInFlight = false;
    private boolean migrating = false;
    private boolean observersRegistered = false;
    private boolean sawDisconnectedOrRouteChange = false;
    private boolean expiredUiActive = false;
    private int requestGeneration = 0;
    private int migrationHopCount = 0;
    private int tokenExpiresServerSec = 0;
    private long tokenFetchedMonoMs = 0L;
    private long tokenTtlMs = 0L;
    private long lastManualCheckMs = 0L;
    private int qrRenderGen = 0;
    private byte[] currentToken = null;

    private final NotificationCenter.NotificationCenterDelegate ncDelegate;

    private void handleNotification(int id, int account) {
        if (isDismissed) {
            return;
        }
        if (id == NotificationCenter.proxySettingsChanged) {
            sawDisconnectedOrRouteChange = true;
            if (isHostAlive() && !migrating && isConnectionReady()) {
                sawDisconnectedOrRouteChange = false;
                forceRefreshOnRouteOrReconnect();
            }
        } else if (id == NotificationCenter.didUpdateConnectionState && account == currentAccount) {
            if (!isConnectionReady()) {
                sawDisconnectedOrRouteChange = true;
            } else if ((sawDisconnectedOrRouteChange || currentToken == null) && isHostAlive() && !migrating) {
                sawDisconnectedOrRouteChange = false;
                forceRefreshOnRouteOrReconnect();
            }
        }
    }

    public static void show(final LoginActivity activity, final int currentAccount) {
        if (activity == null || activity.getParentActivity() == null || activity.isFinishing()) return;
        final Context context = activity.getParentActivity();

        if (activeInstance != null) {
            try {
                activeInstance.bottomSheet.dismiss();
            } catch (Throwable ignored) {}
            activeInstance.cleanupOnDismiss();
        }

        final boolean isRu = LocaleController.getInstance().getCurrentLocaleInfo() != null
                && "ru".equalsIgnoreCase(LocaleController.getInstance().getCurrentLocaleInfo().shortName);
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();

        final BottomSheet.Builder builder = new BottomSheet.Builder(context, false);
        builder.setApplyTopPadding(false);

        int accentColor = pal.accentPrimary;

        final LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(14), AndroidUtilities.dp(24),
                AndroidUtilities.dp(22) + AndroidUtilities.navigationBarHeight);

        // Drag handle
        View pill = new View(context);
        pill.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(2.5f), pal.dark ? 0x44FFFFFF : 0x300F172A));
        container.addView(pill, LayoutHelper.createLinear(40, 4, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14));

        // Colgram QR badge
        FrameLayout badge = new FrameLayout(context);
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setCornerRadius(AndroidUtilities.dp(24));
        badgeBg.setColor((accentColor & 0x00FFFFFF) | 0x1A000000);
        badgeBg.setStroke(AndroidUtilities.dp(1), (accentColor & 0x00FFFFFF) | 0x44000000);
        badge.setBackground(badgeBg);
        ImageView badgeIcon = new ImageView(context);
        badgeIcon.setImageResource(R.drawable.msg_qrcode);
        badgeIcon.setColorFilter(accentColor, PorterDuff.Mode.SRC_IN);
        badgeIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        badge.addView(badgeIcon, LayoutHelper.createFrame(26, 26, Gravity.CENTER));
        container.addView(badge, LayoutHelper.createLinear(48, 48, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 10));

        // Title
        TextView titleView = new TextView(context);
        titleView.setText(isRu ? "Вход по QR-коду" : "Log in by QR Code");
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(pal.textPrimary);
        titleView.setGravity(Gravity.CENTER_HORIZONTAL);
        container.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        // Subtitle instructions
        TextView descView = new TextView(context);
        descView.setText(isRu
                ? "Откройте Telegram на другом устройстве:\nНастройки → Устройства → Подключить устройство\nи наведите камеру на этот экран."
                : "Open Telegram on your other device:\nSettings → Devices → Link Desktop Device\nand point your camera at this screen.");
        descView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        descView.setTextColor(pal.textSecondary);
        descView.setGravity(Gravity.CENTER_HORIZONTAL);
        descView.setLineSpacing(AndroidUtilities.dp(2), 1.0f);
        container.addView(descView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 16));

        // QR Frame with crisp white border + elevation so it stands out cleanly in both Light & Dark themes
        final FrameLayout qrFrame = new FrameLayout(context);
        GradientDrawable qrCardBg = new GradientDrawable();
        qrCardBg.setColor(0xFFFFFFFF);
        qrCardBg.setCornerRadius(AndroidUtilities.dp(18));
        qrCardBg.setStroke(AndroidUtilities.dp(1), pal.dark ? 0x22FFFFFF : 0x220F172A);
        qrFrame.setBackground(qrCardBg);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            qrFrame.setElevation(AndroidUtilities.dp(4));
        }
        qrFrame.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(12), AndroidUtilities.dp(12), AndroidUtilities.dp(12));

        final ImageView qrImageView = new ImageView(context);
        qrImageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qrFrame.addView(qrImageView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        final RadialProgressView progressView = new RadialProgressView(context);
        progressView.setSize(AndroidUtilities.dp(36));
        progressView.setProgressColor(accentColor);
        qrFrame.addView(progressView, LayoutHelper.createFrame(48, 48, Gravity.CENTER));

        int minScreen = Math.min(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y);
        int qrSideDp = Math.max(176, Math.min(236, Math.round((minScreen * 0.56f) / Math.max(1f, AndroidUtilities.density))));
        container.addView(qrFrame, LayoutHelper.createLinear(qrSideDp, qrSideDp, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 12));

        // Status / hint text
        final TextView statusText = new TextView(context);
        statusText.setText(isRu ? "Генерация QR-кода..." : "Generating QR code...");
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        statusText.setTextColor(pal.textSecondary);
        statusText.setGravity(Gravity.CENTER_HORIZONTAL);
        container.addView(statusText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        // 1s live expiry countdown ticker
        final TextView countdownView = new TextView(context);
        countdownView.setText("");
        countdownView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        countdownView.setTypeface(AndroidUtilities.bold());
        countdownView.setTextColor(pal.textSecondary);
        countdownView.setGravity(Gravity.CENTER_HORIZONTAL);
        container.addView(countdownView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        // Action buttons row: "Проверить сейчас" + explicit "Обновить QR"
        final LinearLayout actionsRow = new LinearLayout(context);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER);

        final LinearLayout checkBtn = new LinearLayout(context);
        checkBtn.setOrientation(LinearLayout.HORIZONTAL);
        checkBtn.setGravity(Gravity.CENTER);
        checkBtn.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(9), AndroidUtilities.dp(12), AndroidUtilities.dp(9));
        ColgramMenuChrome.attachTactileFeedback(checkBtn, 20,
                (accentColor & 0x00FFFFFF) | 0x1A000000,
                (accentColor & 0x00FFFFFF) | 0x55000000,
                (accentColor & 0x00FFFFFF) | 0x33000000);
        ImageView checkIcon = new ImageView(context);
        checkIcon.setImageResource(R.drawable.msg_check_s);
        checkIcon.setColorFilter(accentColor, PorterDuff.Mode.SRC_IN);
        checkIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        checkBtn.addView(checkIcon, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));
        final TextView checkLabel = new TextView(context);
        checkLabel.setText(isRu ? "Проверить сейчас" : "Check now");
        checkLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        checkLabel.setTypeface(AndroidUtilities.bold());
        checkLabel.setTextColor(accentColor);
        checkLabel.setSingleLine(true);
        checkBtn.addView(checkLabel, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        actionsRow.addView(checkBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.15f, 0, 0, 8, 0));

        final LinearLayout refreshBtn = new LinearLayout(context);
        refreshBtn.setOrientation(LinearLayout.HORIZONTAL);
        refreshBtn.setGravity(Gravity.CENTER);
        refreshBtn.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(9), AndroidUtilities.dp(12), AndroidUtilities.dp(9));
        ColgramMenuChrome.attachTactileFeedback(refreshBtn, 20,
                pal.chipSurface, pal.borderSubtle, pal.dark ? 0x26FFFFFF : 0x180F172A);
        ImageView refreshIcon = new ImageView(context);
        refreshIcon.setImageResource(R.drawable.msg_retry);
        refreshIcon.setColorFilter(pal.textPrimary, PorterDuff.Mode.SRC_IN);
        refreshIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        refreshBtn.addView(refreshIcon, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));
        final TextView refreshLabel = new TextView(context);
        refreshLabel.setText(isRu ? "Обновить QR" : "Refresh QR");
        refreshLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        refreshLabel.setTypeface(AndroidUtilities.bold());
        refreshLabel.setTextColor(pal.textPrimary);
        refreshLabel.setSingleLine(true);
        refreshBtn.addView(refreshLabel, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        actionsRow.addView(refreshBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        container.addView(actionsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        // Cancel button
        final TextView cancelBtn = new TextView(context);
        cancelBtn.setText(isRu ? "Отмена" : "Cancel");
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        cancelBtn.setTypeface(AndroidUtilities.bold());
        cancelBtn.setTextColor(pal.textPrimary);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setMinHeight(AndroidUtilities.dp(44));
        cancelBtn.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(10), AndroidUtilities.dp(16), AndroidUtilities.dp(10));
        ColgramMenuChrome.attachTactileFeedback(cancelBtn, 12,
                pal.chipSurface, pal.borderSubtle, pal.dark ? 0x26FFFFFF : 0x180F172A);
        container.addView(cancelBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        ScrollView scrollView = new ScrollView(context);
        scrollView.addView(container);
        builder.setCustomView(scrollView);

        final BottomSheet bottomSheet = builder.create();
        ColgramAeroStyler.applyFlagshipSheetChrome(bottomSheet, scrollView, pal);

        final ColgramQRLoginBottomSheet instance = new ColgramQRLoginBottomSheet(
                activity, currentAccount, bottomSheet, qrImageView, progressView, statusText, countdownView, pal, isRu);
        activeInstance = instance;

        checkBtn.setOnClickListener(v -> {
            long now = SystemClock.uptimeMillis();
            if (now - instance.lastManualCheckMs < MANUAL_CHECK_DEBOUNCE_MS || instance.scanInFlight || instance.migrating) {
                return;
            }
            instance.lastManualCheckMs = now;
            instance.onTokenScanned(false);
        });
        refreshBtn.setOnClickListener(v -> instance.forceRefreshQr());
        cancelBtn.setOnClickListener(v -> bottomSheet.dismiss());

        final DialogInterface.OnDismissListener onDismiss = dialog -> instance.cleanupOnDismiss();
        if (activity.showDialog(bottomSheet, true, onDismiss) == null) {
            instance.cleanupOnDismiss();
            return;
        }

        instance.registerObservers();
        // Start MTProto QR Export Flow (push + expiry refresh only; no polling storm)
        instance.startQrExport();
    }

    private void registerObservers() {
        if (observersRegistered || isDismissed) {
            return;
        }
        observersRegistered = true;
        try {
            NotificationCenter.getInstance(currentAccount).addObserver(ncDelegate, NotificationCenter.didUpdateConnectionState);
            NotificationCenter.getGlobalInstance().addObserver(ncDelegate, NotificationCenter.proxySettingsChanged);
        } catch (Throwable ignored) {}
    }

    private void unregisterObservers() {
        if (!observersRegistered) {
            return;
        }
        observersRegistered = false;
        try {
            NotificationCenter.getInstance(currentAccount).removeObserver(ncDelegate, NotificationCenter.didUpdateConnectionState);
        } catch (Throwable ignored) {}
        try {
            NotificationCenter.getGlobalInstance().removeObserver(ncDelegate, NotificationCenter.proxySettingsChanged);
        } catch (Throwable ignored) {}
    }

    private boolean isConnectionReady() {
        try {
            int state = ConnectionsManager.getInstance(currentAccount).getConnectionState();
            return state == ConnectionsManager.ConnectionStateConnected;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void cleanupOnDismiss() {
        isDismissed = true;
        scanInFlight = false;
        exportInFlight = false;
        migrating = false;
        requestGeneration++;
        cancelRefresh();
        cancelCountdown();
        cancelWatchdog();
        cancelActiveRequests();
        unregisterObservers();
        if (activeInstance == this) {
            activeInstance = null;
        }
    }

    private void sendTrackedRequest(TLObject req, RequestDelegate callback, int flags) {
        sendTrackedRequest(req, callback, flags, ConnectionsManager.DEFAULT_DATACENTER_ID);
    }

    private void sendTrackedRequest(TLObject req, RequestDelegate callback, int flags, int datacenterId) {
        if (isDismissed || activity == null) return;
        final int[] reqBox = new int[1];
        final int gen = requestGeneration;
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        armWatchdog(gen);
        final RequestDelegate uiDelegate = (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (reqBox[0] != 0) {
                activeRequestIds.remove(Integer.valueOf(reqBox[0]));
            }
            if (activeRequestIds.isEmpty()) {
                cancelWatchdog();
            }
            if (!ColgramQrAuthPolicy.isRequestGenerationCurrent(gen, requestGeneration, isDismissed)) {
                return;
            }
            callback.run(response, error);
        });
        int reqId;
        if (datacenterId == ConnectionsManager.DEFAULT_DATACENTER_ID) {
            reqId = cm.sendRequest(req, uiDelegate, flags);
        } else {
            reqId = cm.sendRequest(req, uiDelegate, null, null, flags, datacenterId, ConnectionsManager.ConnectionTypeGeneric, true);
        }
        reqBox[0] = reqId;
        if (reqId != 0) {
            activeRequestIds.add(reqId);
            cm.bindRequestToGuid(reqId, activity.getClassGuid());
        }
    }

    private void cancelActiveRequests() {
        if (activeRequestIds.isEmpty()) return;
        ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        for (int i = 0; i < activeRequestIds.size(); i++) {
            int reqId = activeRequestIds.get(i);
            if (reqId != 0) {
                cm.cancelRequest(reqId, true);
            }
        }
        activeRequestIds.clear();
    }

    private void armWatchdog(final int gen) {
        cancelWatchdog();
        watchdogRunnable = () -> {
            watchdogRunnable = null;
            if (!isHostAlive() || gen != requestGeneration) {
                return;
            }
            cancelActiveRequests();
            requestGeneration++;
            exportInFlight = false;
            scanInFlight = false;
            migrating = false;
            progressView.setVisibility(View.GONE);
            statusText.setText(isRu ? "Таймаут сети — обновляем QR…" : "Request timed out — refreshing…");
            scheduleRefresh(1500L);
        };
        handler.postDelayed(watchdogRunnable, ColgramQrAuthPolicy.WATCHDOG_TIMEOUT_MS);
    }

    private void cancelWatchdog() {
        if (watchdogRunnable != null) {
            handler.removeCallbacks(watchdogRunnable);
            watchdogRunnable = null;
        }
    }

    /**
     * Called whenever MTProto receives TL_updateLoginToken (push notification from server).
     */
    public static void onLoginTokenUpdate(final int account) {
        AndroidUtilities.runOnUIThread(() -> {
            if (activeInstance != null && !activeInstance.isDismissed
                    && activeInstance.currentAccount == account
                    && !activeInstance.scanInFlight && !activeInstance.migrating) {
                activeInstance.onTokenScanned(false);
            }
        });
    }

    private ColgramQRLoginBottomSheet(LoginActivity activity, int currentAccount, BottomSheet bottomSheet,
                                      ImageView qrImageView, RadialProgressView progressView,
                                      TextView statusText, TextView countdownView,
                                      ColgramAeroStyler.Palette palette, boolean isRu) {
        this.activity = activity;
        this.currentAccount = currentAccount;
        this.bottomSheet = bottomSheet;
        this.qrImageView = qrImageView;
        this.progressView = progressView;
        this.statusText = statusText;
        this.countdownView = countdownView;
        this.palette = palette;
        this.isRu = isRu;
        this.ncDelegate = (id, account, args) -> handleNotification(id, account);
    }

    private boolean isHostAlive() {
        return !isDismissed && activity != null && !activity.isFinishing()
                && activity.getParentActivity() != null && !activity.getParentActivity().isFinishing();
    }

    private void showSpinner() {
        progressView.animate().cancel();
        progressView.setAlpha(1f);
        progressView.setVisibility(View.VISIBLE);
    }

    private ArrayList<Long> collectExceptIds() {
        ArrayList<Long> ids = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                UserConfig uc = UserConfig.getInstance(a);
                if (uc != null && uc.isClientActivated()) {
                    long uid = uc.getClientUserId();
                    if (uid != 0L && !ids.contains(uid)) {
                        ids.add(uid);
                    }
                }
            } catch (Throwable ignored) {}
        }
        return ids;
    }

    private void forceRefreshQr() {
        if (!isHostAlive()) return;
        cancelRefresh();
        cancelCountdown();
        cancelWatchdog();
        cancelActiveRequests();
        requestGeneration++;
        exportInFlight = false;
        scanInFlight = false;
        migrating = false;
        migrationHopCount = 0;
        currentToken = null;
        expiredUiActive = false;
        tokenExpiresServerSec = 0;
        tokenTtlMs = 0L;
        qrImageView.setAlpha(0.55f);
        showSpinner();
        statusText.setText(isRu ? "Обновление QR-кода..." : "Refreshing QR code...");
        countdownView.setText("");
        startQrExport();
    }

    private void forceRefreshOnRouteOrReconnect() {
        if (!isHostAlive() || migrating) return;
        cancelRefresh();
        cancelCountdown();
        cancelWatchdog();
        cancelActiveRequests();
        requestGeneration++;
        exportInFlight = false;
        scanInFlight = false;
        currentToken = null;
        expiredUiActive = false;
        tokenExpiresServerSec = 0;
        tokenTtlMs = 0L;
        if (qrImageView.getDrawable() == null) {
            showSpinner();
        }
        statusText.setText(isRu ? "Обновляем QR после смены маршрута..." : "Refreshing QR after route change...");
        startQrExport();
    }

    private void startQrExport() {
        if (!isHostAlive() || exportInFlight || migrating) return;
        exportInFlight = true;

        if (qrImageView.getDrawable() == null) {
            showSpinner();
        }

        TLRPC.TL_auth_exportLoginToken req = new TLRPC.TL_auth_exportLoginToken();
        req.api_id = BuildVars.APP_ID;
        req.api_hash = BuildVars.APP_HASH;
        req.except_ids = collectExceptIds();

        int flags = ConnectionsManager.RequestFlagEnableUnauthorized
                | ConnectionsManager.RequestFlagFailOnServerErrors
                | ConnectionsManager.RequestFlagWithoutLogin;

        sendTrackedRequest(req, (response, error) -> {
            exportInFlight = false;
            if (!isHostAlive()) return;

            if (error == null && response != null) {
                if (response instanceof TLRPC.TL_auth_loginToken) {
                    handleLoginTokenResponse((TLRPC.TL_auth_loginToken) response, false, false);
                } else if (response instanceof TLRPC.TL_auth_loginTokenMigrateTo) {
                    handleMigration((TLRPC.TL_auth_loginTokenMigrateTo) response);
                } else if (response instanceof TLRPC.TL_auth_loginTokenSuccess) {
                    onSuccess((TLRPC.TL_auth_loginTokenSuccess) response);
                }
            } else {
                String err = (error != null && error.text != null) ? error.text : "UNKNOWN";
                if (ColgramQrAuthPolicy.isExpiredTokenError(err)) {
                    currentToken = null;
                    expiredUiActive = false;
                    tokenExpiresServerSec = 0;
                    tokenTtlMs = 0L;
                    startQrExport();
                } else if (ColgramQrAuthPolicy.isTwoFactorError(err)) {
                    on2FARequired();
                } else {
                    FileLog.e("QR export error: " + err);
                    statusText.setText(isRu ? "Ошибка запроса: " + err : "Request error: " + err);
                    progressView.setVisibility(View.GONE);
                    scheduleRefresh(5000L);
                }
            }
        }, flags);
    }

    private void onTokenScanned(final boolean silent) {
        if (!isHostAlive() || scanInFlight || migrating) return;
        scanInFlight = true;

        if (!silent) {
            statusText.setText(isRu ? "Подтверждение авторизации..." : "Confirming authorization...");
            showSpinner();
        }

        TLRPC.TL_auth_exportLoginToken req = new TLRPC.TL_auth_exportLoginToken();
        req.api_id = BuildVars.APP_ID;
        req.api_hash = BuildVars.APP_HASH;
        req.except_ids = collectExceptIds();

        int flags = ConnectionsManager.RequestFlagEnableUnauthorized
                | ConnectionsManager.RequestFlagFailOnServerErrors
                | ConnectionsManager.RequestFlagWithoutLogin;

        sendTrackedRequest(req, (response, error) -> {
            scanInFlight = false;
            if (!isHostAlive()) return;

            if (error == null && response != null) {
                if (response instanceof TLRPC.TL_auth_loginTokenSuccess) {
                    onSuccess((TLRPC.TL_auth_loginTokenSuccess) response);
                } else if (response instanceof TLRPC.TL_auth_loginTokenMigrateTo) {
                    handleMigration((TLRPC.TL_auth_loginTokenMigrateTo) response);
                } else if (response instanceof TLRPC.TL_auth_loginToken) {
                    handleLoginTokenResponse((TLRPC.TL_auth_loginToken) response, true, silent);
                }
            } else {
                String err = (error != null && error.text != null) ? error.text : "UNKNOWN";
                if (ColgramQrAuthPolicy.isTwoFactorError(err)) {
                    on2FARequired();
                } else if (ColgramQrAuthPolicy.isExpiredTokenError(err)) {
                    currentToken = null;
                    expiredUiActive = false;
                    tokenExpiresServerSec = 0;
                    tokenTtlMs = 0L;
                    statusText.setText(isRu ? "QR-код истёк — обновляем…" : "QR expired — refreshing…");
                    startQrExport();
                } else if (!silent) {
                    FileLog.e("QR token confirm error: " + err);
                    statusText.setText(isRu ? "Нажмите «Проверить сейчас» или «Обновить QR»" : "Tap 'Check now' or 'Refresh QR'");
                    progressView.setVisibility(View.GONE);
                }
            }
        }, flags);
    }

    private void handleLoginTokenResponse(final TLRPC.TL_auth_loginToken tokenObj, final boolean fromCheck, final boolean silent) {
        if (tokenObj == null || tokenObj.token == null || tokenObj.token.length == 0) {
            return;
        }
        boolean sameToken = currentToken != null && Arrays.equals(currentToken, tokenObj.token);
        int currentServerSec = ConnectionsManager.getInstance(currentAccount).getCurrentTime();
        tokenExpiresServerSec = tokenObj.expires;
        tokenFetchedMonoMs = SystemClock.elapsedRealtime();
        int remSec = Math.max(0, tokenExpiresServerSec - currentServerSec);
        tokenTtlMs = (long) remSec * 1000L;

        long delayMs = ColgramQrAuthPolicy.computeNextRefreshDelayMs(tokenExpiresServerSec, currentServerSec, sameToken);

        if (!sameToken || qrImageView.getDrawable() == null) {
            migrationHopCount = 0;
            currentToken = tokenObj.token;
            expiredUiActive = false;
            qrImageView.setAlpha(1f);
            String b64 = Base64.encodeToString(currentToken, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            generateAndDisplayQR("tg://login?token=" + b64, qrImageView.getDrawable() == null);
            statusText.setText(isRu ? "Наведите камеру Telegram на QR-код" : "Scan QR code with Telegram camera");
            startCountdown();
            scheduleRefresh(delayMs);
        } else {
            if (!silent) {
                progressView.setVisibility(View.GONE);
                statusText.setText(isRu ? "Наведите камеру Telegram на QR-код" : "Scan QR code with Telegram camera");
            }
            startCountdown();
            if (!fromCheck || remSec <= 6 || refreshRunnable == null) {
                scheduleRefresh(delayMs);
            }
        }
    }

    private void handleMigration(final TLRPC.TL_auth_loginTokenMigrateTo migrate) {
        if (!isHostAlive() || migrate == null || migrating) return;
        if (migrationHopCount >= 4) {
            migrationHopCount = 0;
            currentToken = null;
            expiredUiActive = false;
            statusText.setText(isRu ? "Не удалось переключить датацентр — обновляем QR…" : "Datacenter switch failed — refreshing QR…");
            scheduleRefresh(1500L);
            return;
        }
        migrationHopCount++;

        cancelRefresh();
        cancelCountdown();
        cancelWatchdog();
        cancelActiveRequests();
        requestGeneration++;
        exportInFlight = false;
        scanInFlight = false;
        migrating = true;

        statusText.setText(isRu ? "Переключение датацентра..." : "Migrating datacenter...");
        countdownView.setText("");
        showSpinner();

        final int targetDcId = migrate.dc_id;
        Utilities.stageQueue.postRunnable(() -> {
            try {
                ConnectionsManager.getInstance(currentAccount).setDefaultDatacenterId(targetDcId);
            } catch (Throwable ignored) {}
        });

        TLRPC.TL_auth_importLoginToken importReq = new TLRPC.TL_auth_importLoginToken();
        importReq.token = migrate.token;

        int flags = ConnectionsManager.RequestFlagEnableUnauthorized
                | ConnectionsManager.RequestFlagFailOnServerErrors
                | ConnectionsManager.RequestFlagWithoutLogin;

        sendTrackedRequest(importReq, (response, error) -> {
            migrating = false;
            if (!isHostAlive()) return;

            if (error == null && response != null) {
                if (response instanceof TLRPC.TL_auth_loginTokenSuccess) {
                    onSuccess((TLRPC.TL_auth_loginTokenSuccess) response);
                } else if (response instanceof TLRPC.TL_auth_loginTokenMigrateTo) {
                    handleMigration((TLRPC.TL_auth_loginTokenMigrateTo) response);
                } else if (response instanceof TLRPC.TL_auth_loginToken) {
                    handleLoginTokenResponse((TLRPC.TL_auth_loginToken) response, false, false);
                }
            } else {
                String err = (error != null && error.text != null) ? error.text : "UNKNOWN";
                if (ColgramQrAuthPolicy.isTwoFactorError(err)) {
                    on2FARequired();
                } else {
                    FileLog.e("QR import error on DC " + targetDcId + ": " + err);
                    currentToken = null;
                    expiredUiActive = false;
                    tokenExpiresServerSec = 0;
                    tokenTtlMs = 0L;
                    statusText.setText(isRu ? "Обновляем QR после смены датацентра…" : "Refreshing QR after datacenter switch…");
                    scheduleRefresh(800L);
                }
            }
        }, flags, targetDcId);
    }

    private void startCountdown() {
        cancelCountdown();
        updateCountdownUi();
        countdownRunnable = new Runnable() {
            @Override
            public void run() {
                if (!isHostAlive() || migrating) {
                    return;
                }
                int remSec = updateCountdownUi();
                if (remSec > 0) {
                    handler.postDelayed(this, COUNTDOWN_TICK_MS);
                } else if (!exportInFlight) {
                    startQrExport();
                }
            }
        };
        handler.postDelayed(countdownRunnable, COUNTDOWN_TICK_MS);
    }

    private int updateCountdownUi() {
        int remSec = ColgramQrAuthPolicy.computeCountdownRemainingSec(
                tokenTtlMs, tokenFetchedMonoMs, SystemClock.elapsedRealtime());
        if (remSec > 0) {
            expiredUiActive = false;
            if (qrImageView.getDrawable() != null) {
                qrImageView.setAlpha(1f);
            }
            countdownView.setTextColor(palette != null ? palette.textSecondary : 0xFF8E96A4);
            countdownView.setText(isRu ? ("Действует ещё " + remSec + " с") : ("Expires in " + remSec + " s"));
        } else {
            if (!expiredUiActive) {
                expiredUiActive = true;
                if (qrImageView.getDrawable() != null) {
                    qrImageView.setAlpha(0.35f);
                }
            }
            countdownView.setTextColor(palette != null ? palette.semanticAmber : 0xFFF59E0B);
            countdownView.setText(isRu ? "QR-код истёк — обновляем…" : "QR code expired — refreshing…");
        }
        return remSec;
    }

    private void cancelCountdown() {
        if (countdownRunnable != null) {
            handler.removeCallbacks(countdownRunnable);
            countdownRunnable = null;
        }
    }

    private void scheduleRefresh(long delayMs) {
        cancelRefresh();
        refreshRunnable = () -> {
            refreshRunnable = null;
            if (isHostAlive() && !migrating) {
                startQrExport();
            }
        };
        handler.postDelayed(refreshRunnable, delayMs);
    }

    private void cancelRefresh() {
        if (refreshRunnable != null) {
            handler.removeCallbacks(refreshRunnable);
            refreshRunnable = null;
        }
    }

    private void generateAndDisplayQR(final String content, final boolean fadeIn) {
        final int gen = ++qrRenderGen;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                HashMap<EncodeHintType, Object> hints = new HashMap<>();
                hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
                hints.put(EncodeHintType.MARGIN, 0);

                TelegramQRCodeWriter writer = new TelegramQRCodeWriter();
                final Bitmap qrBitmap = writer.encode(content, 640, 640, hints, null, 1.0f, 0xFFFFFFFF, 0xFF000000);

                AndroidUtilities.runOnUIThread(() -> {
                    if (qrBitmap != null && !isDismissed && gen == qrRenderGen) {
                        qrImageView.animate().cancel();
                        if (fadeIn) {
                            qrImageView.setAlpha(0f);
                            qrImageView.setImageBitmap(qrBitmap);
                            qrImageView.animate().alpha(expiredUiActive ? 0.35f : 1f).setDuration(220).start();
                        } else {
                            qrImageView.setAlpha(expiredUiActive ? 0.35f : 1f);
                            qrImageView.setImageBitmap(qrBitmap);
                        }
                        if (progressView.getVisibility() == View.VISIBLE) {
                            progressView.animate().alpha(0f).setDuration(140)
                                    .withEndAction(() -> progressView.setVisibility(View.GONE))
                                    .start();
                        }
                    }
                });
            } catch (Throwable t) {
                FileLog.e(t);
            }
        });
    }

    private void onSuccess(final TLRPC.TL_auth_loginTokenSuccess success) {
        cleanupOnDismiss();

        try {
            bottomSheet.dismiss();
        } catch (Throwable ignored) {}

        ColgramUiKit.showNotice(activity, R.drawable.msg_check_s,
                isRu ? "Авторизация успешна!" : "Login successful!", false);

        try {
            if (success != null && success.authorization instanceof TLRPC.TL_auth_authorization) {
                activity.onAuthSuccess((TLRPC.TL_auth_authorization) success.authorization);
            } else {
                ColgramUiKit.showNotice(activity, R.drawable.msg_info,
                        isRu ? "Некорректный ответ авторизации" : "Invalid authorization response", true);
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    private void on2FARequired() {
        cleanupOnDismiss();

        try {
            bottomSheet.dismiss();
        } catch (Throwable ignored) {}

        ColgramUiKit.showNotice(activity, R.drawable.msg_secret,
                isRu ? "Требуется пароль двухэтапной аутентификации" : "2FA password required", false);

        try {
            TL_account.getPassword req = new TL_account.getPassword();
            int reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (resp, err) -> AndroidUtilities.runOnUIThread(() -> {
                if (activity == null || activity.isFinishing() || activity.getParentActivity() == null) return;
                if (err == null && resp instanceof TL_account.Password) {
                    TL_account.Password password = (TL_account.Password) resp;
                    Bundle bundle = new Bundle();
                    SerializedData data = new SerializedData(password.getObjectSize());
                    password.serializeToStream(data);
                    bundle.putString("password", Utilities.bytesToHex(data.toByteArray()));
                    activity.setPage(6, true, bundle, false);
                }
            }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagWithoutLogin);
            if (reqId != 0 && activity != null) {
                ConnectionsManager.getInstance(currentAccount).bindRequestToGuid(reqId, activity.getClassGuid());
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }
}

    // ---- Colgram WARP helpers ----------------------------------------------------------
    private static final org.colgram.core.ColgramOperationGate warpOperationsGate =
            org.colgram.core.ColgramRouteControl.WARP_GATE;
    private static final java.util.concurrent.ExecutorService warpOperations =
            org.colgram.core.ColgramRouteControl.OPERATIONS;
    private static final int REQ_COLGRAM_SUBSCRIPTION_CONSENT = 9184;
    private boolean warpStartPending;
    private long waitingWarpConsent = -1L;
    private long warpRouteEpoch = -1L;
    private long colgramLastWarpTapMs;
    private boolean colgramWarpExternalConfirmed;
    private volatile boolean colgramWarpAllowExternalReplace;
    private String warpUiFailure;
    private int callsRow = -1;
    private int callsDetailRow = -1;
    private int browserRow = -1;
    private int browserDetailRow = -1;
    private int networkModesRow = -1;
    private int colgramBackgroundProxyRow = -1;
    private int colgramDpiRow = -1;
    private int colgramSubscriptionImportRow = -1;
    private int colgramSubscriptionNodeRow = -1;
    private int colgramSubscriptionToggleRow = -1;
    private int colgramSubscriptionRemoveRow = -1;
    private int colgramSubscriptionShadowRow = -1;
    private final ColgramSubscriptionControls colgramSubscription =
            new ColgramSubscriptionControls(this, REQ_COLGRAM_SUBSCRIPTION_CONSENT, this::refreshWarpState);
    private String colgramLastProxyStatus;
    private String colgramLastWarpStatus;
    private String colgramLastBackgroundProxyStatus;
    private String colgramLastDpiStatus;
    private String colgramLastSubscriptionStatus;
    private String colgramLastSubscriptionNode;
    private boolean colgramLastProxyPending;
    private boolean colgramLastWarpDesired;
    private boolean colgramLastSubscriptionActive;
    private final android.os.Handler colgramRouteHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable colgramRouteRefresh = new Runnable() {
        @Override public void run() {
            if (getParentActivity() == null || listAdapter == null) return;
            org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());
            warpStartPending = warpOperationsGate.isPending()
                    && (org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending);
            boolean enabled = colgramRemoteProxyEnabled();
            boolean proxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
            boolean effectiveProxyOn = enabled || proxyPending;
            boolean warpDesired = org.colgram.core.ColgramConfig.isWarpEnabled()
                    || warpStartPending
                    || org.colgram.core.ColgramWarpTunnel.isUp()
                    || org.colgram.core.ColgramWarpTunnel.isReconnecting();
            String proxyStatus = colgramUseProxySubtitle();
            String warpStatus = warpStatusForProxyScreen();
            String background = org.colgram.core.ColgramProxyManager.getBackgroundProxyStatus();
            String dpi = colgramDpiStatus();
            String subscription = colgramSubscription.statusLine();
            boolean subscriptionActive = colgramSubscription.canDisconnect();
            String node = colgramSubscription.nodeLabel();
            if (useProxySettings != effectiveProxyOn) {
                useProxySettings = effectiveProxyOn;
                colgramSeedLastRouteState();
                updateRows(true);
            } else {
                if (proxyPending != colgramLastProxyPending || !android.text.TextUtils.equals(proxyStatus, colgramLastProxyStatus))
                    colgramRefreshBoundRow(useProxyRow);
                if (warpDesired != colgramLastWarpDesired || !android.text.TextUtils.equals(warpStatus, colgramLastWarpStatus))
                    colgramRefreshBoundRow(warpRow);
                if (!android.text.TextUtils.equals(background, colgramLastBackgroundProxyStatus))
                    colgramRefreshBoundRow(colgramBackgroundProxyRow);
                if (!android.text.TextUtils.equals(dpi, colgramLastDpiStatus))
                    colgramRefreshBoundRow(colgramDpiRow);
                if (subscriptionActive != colgramLastSubscriptionActive
                        || !android.text.TextUtils.equals(subscription, colgramLastSubscriptionStatus))
                    colgramRefreshBoundRow(colgramSubscriptionToggleRow);
                if (!android.text.TextUtils.equals(node, colgramLastSubscriptionNode))
                    colgramRefreshBoundRow(colgramSubscriptionNodeRow);
            }
            colgramLastProxyStatus = proxyStatus;
            colgramLastWarpStatus = warpStatus;
            colgramLastBackgroundProxyStatus = background;
            colgramLastDpiStatus = dpi;
            colgramLastSubscriptionStatus = subscription;
            colgramLastSubscriptionActive = subscriptionActive;
            colgramLastSubscriptionNode = node;
            colgramLastProxyPending = proxyPending;
            colgramLastWarpDesired = warpDesired;
            colgramRouteHandler.postDelayed(this, 1000L);
        }
    };

    private boolean colgramRemoteProxyEnabled() {
        if (org.colgram.core.ColgramProxyManager.isDcRemapActive()) return false;
        org.colgram.core.ColgramProxyManager.ProxyItem active = org.colgram.core.ColgramProxyManager.getCurrentActiveProxy();
        return active == null ? org.colgram.core.ColgramProxyManager.isProxyEnabled(getContext()) : !active.isLocalDpi();
    }

    private String colgramUseProxySubtitle() {
        boolean remoteOn = colgramRemoteProxyEnabled();
        boolean pending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
        if (!remoteOn && !pending && org.colgram.core.ColgramConfig.isWarpEnabled()) {
            return ColgramSubscriptionControls.label(
                    "Выключен · трафик через Cloudflare WARP",
                    "Off · routed via Cloudflare WARP");
        }
        android.content.Context subCtx = getContext();
        if (!remoteOn && !pending && subCtx != null
                && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(subCtx)) {
            return ColgramSubscriptionControls.label(
                    "Внешний VPN активен · локальный обход на паузе",
                    "External VPN active · local bypass paused");
        }
        return org.colgram.core.ColgramProxyManager.getProxySelectionStatus();
    }

    private void colgramSeedLastRouteState() {
        org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());
        colgramLastProxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
        colgramLastWarpDesired = org.colgram.core.ColgramConfig.isWarpEnabled()
                || warpStartPending
                || org.colgram.core.ColgramWarpTunnel.isUp()
                || org.colgram.core.ColgramWarpTunnel.isReconnecting();
        colgramLastProxyStatus = colgramUseProxySubtitle();
        colgramLastWarpStatus = warpStatusForProxyScreen();
        colgramLastBackgroundProxyStatus = org.colgram.core.ColgramProxyManager.getBackgroundProxyStatus();
        colgramLastDpiStatus = colgramDpiStatus();
        colgramLastSubscriptionStatus = colgramSubscription.statusLine();
        colgramLastSubscriptionActive = colgramSubscription.canDisconnect();
        colgramLastSubscriptionNode = colgramSubscription.nodeLabel();
    }

    private void colgramRefreshBoundRow(int position) {
        if (position < 0 || listAdapter == null) return;
        if (listView != null) {
            RecyclerView.ViewHolder holder = listView.findViewHolderForAdapterPosition(position);
            if (holder != null) {
                if (holder.itemView instanceof TextCheckCell) {
                    TextCheckCell checkCell = (TextCheckCell) holder.itemView;
                    if (useProxyRow == position) {
                        boolean wantChecked = useProxySettings || org.colgram.core.ColgramProxyManager.isProxySelectionPending();
                        checkCell.setTextAndValueAndCheck(getString(R.string.UseProxySettings),
                                colgramUseProxySubtitle(), checkCell.isChecked(), true, false);
                        if (checkCell.isChecked() != wantChecked) {
                            checkCell.setChecked(wantChecked);
                        }
                        return;
                    }
                    if (warpRow == position) {
                        boolean wantChecked = org.colgram.core.ColgramConfig.isWarpEnabled()
                                || warpStartPending
                                || org.colgram.core.ColgramWarpTunnel.isUp()
                                || org.colgram.core.ColgramWarpTunnel.isReconnecting();
                        checkCell.setEnabled(true);
                        checkCell.setAlpha(1.0f);
                        checkCell.setTextAndValueAndCheck("Использовать Cloudflare WARP",
                                warpStatusForProxyScreen(), checkCell.isChecked(), true, false);
                        if (checkCell.isChecked() != wantChecked) {
                            checkCell.setChecked(wantChecked);
                        }
                        return;
                    }
                }
                listAdapter.onBindViewHolder(holder, position);
                holder.itemView.requestLayout();
                return;
            }
        }
        listAdapter.notifyItemChanged(position);
    }

    private String colgramDpiStatus() {
        android.content.Context dpiCtx = getContext();
        if (dpiCtx != null && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(dpiCtx)) {
            return ColgramSubscriptionControls.label(
                    "Внешний VPN активен · локальный обход на паузе",
                    "External VPN active · local bypass paused");
        }
        if (!org.colgram.core.ColgramDpiBypass.isBound()) return org.colgram.core.ColgramDpiBypass.upstreamStatus();
        if (org.colgram.core.ColgramConfig.isWarpEnabled() && org.colgram.core.ColgramWarpTunnel.isConnected()) {
            return ColgramSubscriptionControls.label("всегда включён · поверх WARP", "Always on · WARP active above it");
        }
        org.colgram.core.ColgramProxyManager.ProxyItem active = org.colgram.core.ColgramProxyManager.getCurrentActiveProxy();
        if (active == null || !active.isLocalDpi()) return ColgramSubscriptionControls.label("всегда включён · поверх выбранного транспорта", "Always on · selected transport above it");
        if (org.colgram.core.ColgramDpiBypass.bytesFromTarget() > 0 && org.colgram.core.ColgramProxyManager.isTelegramConnected()) {
            String engineTag = org.colgram.core.ColgramNativeDesync.isAvailable()
                    ? (org.colgram.core.ColgramDpiBypass.isCellularNetwork() ? " · ByeDPI 4G" : " · ByeDPI")
                    : "";
            return org.colgram.core.ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork()
                    ? ColgramSubscriptionControls.label("WSS-мост активен" + engineTag + " · подключён", "WSS bridge active" + engineTag + " · connected")
                    : ColgramSubscriptionControls.label("подключён к Telegram" + engineTag, "Connected to Telegram" + engineTag);
        }
        return org.colgram.core.ColgramDpiBypass.upstreamStatus();
    }

    private void colgramShowSourceDiagnostics() {
        if (getParentActivity() == null) return;
        ColgramUiKit.showInfoSheet(
                getParentActivity(),
                getResourceProvider(),
                org.telegram.messenger.R.drawable.msg_online,
                ColgramSubscriptionControls.label("Источники прокси", "Proxy Sources"),
                org.colgram.core.ColgramProxyManager.getSourceDiagnostics(),
                ColgramSubscriptionControls.label("Найти ещё прокси", "Find more proxies"),
                () -> {
                    org.colgram.core.ColgramProxyManager.checkPoolNow();
                    ColgramUiKit.showNotice(
                            this,
                            org.telegram.messenger.R.drawable.msg_search,
                            ColgramSubscriptionControls.label("Ищем и проверяем рабочие прокси...", "Scanning for working proxies..."),
                            false
                    );
                },
                ColgramSubscriptionControls.label("Закрыть", "Close"),
                null,
                true
        );
    }

    private boolean warpRequested(long token) {
        return token >= 0 && warpOperationsGate.isCurrent(token)
                && org.colgram.core.ColgramRouteEpoch.isCurrent(warpRouteEpoch)
                && org.colgram.core.ColgramConfig.isWarpEnabled();
    }

    private void toggleWarpFromProxyScreen() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (org.colgram.core.ColgramWarpState.shouldIgnoreRapidTap(colgramLastWarpTapMs, now)) return;
        colgramLastWarpTapMs = now;
        org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());
        if (org.colgram.core.ColgramWarpState.shouldCancelOnTap(
                org.colgram.core.ColgramConfig.isWarpEnabled(),
                warpOperationsGate.isPending() || warpStartPending,
                org.colgram.core.ColgramWarpTunnel.isUp(),
                org.colgram.core.ColgramWarpTunnel.isReconnecting())) {
            cancelWarpFromProxyScreen();
        } else {
            startWarpFromProxyScreen();
        }
    }

    private void startWarpFromProxyScreen() {
        final android.content.Context source = getContext();
        if (source == null || getParentActivity() == null) return;
        final android.content.Context context = source.getApplicationContext();
        if (!org.colgram.core.ColgramWarpTunnel.isBackendAvailable()) {
            ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, "WARP-бэкенд отсутствует в этой сборке", true);
            return;
        }
        // COLGRAM_CG64_WARP_EXT_VPN_CONFIRM = 1
        if (!colgramWarpExternalConfirmed
                && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(context)) {
            ColgramUiKit.showConfirmSheet(
                    getParentActivity(),
                    getResourceProvider(),
                    org.telegram.messenger.R.drawable.msg_info,
                    ColgramSubscriptionControls.label("Внешний VPN активен", "External VPN active"),
                    ColgramSubscriptionControls.label(
                            "Включение Cloudflare WARP займёт слот Android VPN и отключит текущий внешний VPN. Продолжить?",
                            "Enabling Cloudflare WARP takes the Android VPN slot and disconnects the current external VPN. Continue?"),
                    ColgramSubscriptionControls.label("Заменить", "Replace"),
                    false,
                    () -> {
                        colgramWarpExternalConfirmed = true;
                        try {
                            startWarpFromProxyScreen();
                        } finally {
                            colgramWarpExternalConfirmed = false;
                        }
                    },
                    ColgramSubscriptionControls.label("Отмена", "Cancel"),
                    null
            );
            return;
        }
        colgramWarpAllowExternalReplace = colgramWarpExternalConfirmed;
        colgramSubscription.abandonConsent();
        org.colgram.core.ColgramProxyManager.cancelProxySelection();
        if (org.colgram.core.ColgramWarpTunnel.isUp() || org.colgram.core.ColgramWarpTunnel.isReconnecting()) {
            org.colgram.core.ColgramWarpTunnel.cancelPendingStart();
        }
        final long token = warpOperationsGate.begin();
        warpRouteEpoch = org.colgram.core.ColgramRouteEpoch.next();
        waitingWarpConsent = token;
        warpStartPending = true;
        warpUiFailure = null;
        org.colgram.core.ColgramConfig.setWarpEnabled(true);
        org.colgram.core.ColgramWarpTunnel.clearFailure();
        refreshWarpState();
        warpOperations.execute(() -> {
            if (!warpRequested(token)) {
                warpOperationsGate.finish(token);
                return;
            }
            try {
                // colgram-cg54-warp-start-bg-teardown
                colgramSubscription.stopForAlternativeRoute(context);
                org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(context);
                if (!warpRequested(token)) {
                    warpOperationsGate.finish(token);
                    return;
                }
                // MASQUE obtains its own identity in the isolated service. Only WireGuard needs this registration.
                if (!org.colgram.core.ColgramMasqueNative.isAvailableForProbe()
                        && !org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()
                        && !org.colgram.core.ColgramWarp.isRegistered()) {
                    org.colgram.core.ColgramWarp.register(context);
                }
                AndroidUtilities.runOnUIThread(() -> {
                    if (warpRequested(token)) prepareAndStartWarp();
                    else {
                        warpOperationsGate.finish(token);
                        warpStartPending = false;
                    }
                });
            } catch (Throwable failure) {
                completeWarpAttempt(token, context, failure.getMessage());
            }
        });
    }

    private void cancelWarpFromProxyScreen() {
        final long stopEpoch = org.colgram.core.ColgramRouteEpoch.next();
        warpOperationsGate.cancel();
        waitingWarpConsent = -1L;
        colgramWarpAllowExternalReplace = false;
        warpStartPending = false;
        warpUiFailure = null;
        org.colgram.core.ColgramConfig.setWarpEnabled(false);
        org.colgram.core.ColgramWarpTunnel.cancelPendingStart();
        final android.content.Context source = getContext();
        if (source != null) {
            final android.content.Context context = source.getApplicationContext();
            Thread stopThread = new Thread(() -> {
                // colgram-cg54-cancel-epoch-guard
                if (org.colgram.core.ColgramRouteEpoch.isCurrent(stopEpoch)
                        && !org.colgram.core.ColgramConfig.isWarpEnabled()) {
                    org.colgram.core.ColgramWarpTunnel.stop(context);
                    if (org.colgram.core.ColgramRouteEpoch.isCurrent(stopEpoch)) {
                        org.colgram.core.ColgramProxyManager.ensureLocalBaseRoute(context);
                    }
                }
                refreshWarpState();
            }, "colgram-warp-cancel");
            stopThread.setDaemon(true);
            stopThread.start();
        }
        refreshWarpState();
    }

    private void prepareAndStartWarp() {
        final long token = waitingWarpConsent;
        if (!warpRequested(token)) {
            warpOperationsGate.finish(token);
            warpStartPending = false;
            return;
        }
        if (getParentActivity() == null) {
            cancelWarpFromProxyScreen();
            return;
        }
        if (!colgramWarpAllowExternalReplace
                && getContext() != null
                && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(getContext())) {
            cancelWarpFromProxyScreen();
            ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info,
                    ColgramSubscriptionControls.label(
                            "Активен внешний VPN — запуск WARP отменён",
                            "External VPN active — WARP start cancelled"),
                    false);
            return;
        }
        try {
            android.content.Intent prepare = android.net.VpnService.prepare(getParentActivity());
            if (prepare != null) startActivityForResult(prepare, REQ_WARP_CONSENT);
            else bringWarpUp();
        } catch (Throwable failure) {
            completeWarpAttempt(token, getContext(), failure.getMessage());
        }
    }

    private void bringWarpUp() {
        final long token = waitingWarpConsent;
        final long routeEpoch = warpRouteEpoch;
        waitingWarpConsent = -1L;
        final android.content.Context source = getContext();
        if (source == null || !warpRequested(token)) {
            warpOperationsGate.finish(token);
            warpStartPending = false;
            return;
        }
        final android.content.Context context = source.getApplicationContext();
        warpOperations.execute(() -> {
            if (!warpRequested(token)) {
                warpOperationsGate.finish(token);
                return;
            }
            String error = null;
            try {
                ColgramSubscriptionControls.stopStoredProfile(context);
                org.colgram.core.ColgramConfig.setAutoProxyEnabled(false);
                org.colgram.core.ColgramConfig.setDcRemapEnabled(false);
                org.colgram.core.ColgramConfig.setIpv6BypassEnabled(false);
                org.colgram.core.ColgramProxyManager.applyDcRemap(false);
                // colgram-cg54-disable-proxy-sync
                org.colgram.core.ColgramProxyManager.disableProxySync(context);
                if (!warpRequested(token)) {
                    warpOperationsGate.finish(token);
                    return;
                }
                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch, true);
            } catch (Throwable failure) {
                error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
            }
            completeWarpAttempt(token, context, error);
        });
    }

    private void completeWarpAttempt(long token, android.content.Context context, String error) {
        AndroidUtilities.runOnUIThread(() -> {
            boolean currentToken = warpOperationsGate.isCurrent(token);
            warpOperationsGate.finish(token);
            if (!currentToken || !org.colgram.core.ColgramRouteEpoch.isCurrent(warpRouteEpoch)) {
                if (currentToken) {
                    warpStartPending = false;
                    colgramWarpAllowExternalReplace = false;
                }
                refreshWarpState();
                return;
            }
            warpStartPending = false;
            colgramWarpAllowExternalReplace = false;
            if (error != null || !org.colgram.core.ColgramWarpTunnel.isUp()) {
                org.colgram.core.ColgramWarpTunnel.engageBypassFailover(context, error, false);
                warpUiFailure = org.colgram.core.ColgramWarpTunnel.failoverStatus();
                if (warpUiFailure == null || warpUiFailure.isEmpty()) {
                    warpUiFailure = error == null ? "туннель не запущен · работает авто-обход" : error;
                }
                if (getParentActivity() != null && context != null) {
                    ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, warpUiFailure, false);
                }
            }
            refreshWarpState();
        });
    }

    private String warpStatusForProxyScreen() {
        // colgram-cg54-warp-status-copy
        if (org.colgram.core.ColgramWarpTunnel.isReconnecting()) {
            String stage = org.colgram.core.ColgramWarpMasqueTunnel.startupStage();
            if (stage == null || stage.isEmpty()) stage = "Переподключение WARP…";
            return stage + " · нажмите для отмены";
        }
        if ((org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending) && warpOperationsGate.isPending()) {
            String stage = org.colgram.core.ColgramWarpMasqueTunnel.startupStage();
            if (stage == null) stage = waitingWarpConsent >= 0 ? "Разрешение VPN" : "Запуск";
            return stage + " · нажмите для отмены";
        }
        if (org.colgram.core.ColgramWarpTunnel.isConnected()) return org.colgram.core.ColgramProxyManager.isTelegramConnected()
                ? "WARP подключён · Telegram доступен" : "WARP подключён · ожидаем связь с Telegram";
        if (org.colgram.core.ColgramWarpTunnel.isUp()) return "Подключается · нажмите для отмены";
        if (org.colgram.core.ColgramWarpTunnel.isFailoverBypassActive()) {
            String failover = org.colgram.core.ColgramWarpTunnel.failoverStatus();
            if (failover != null && !failover.isEmpty()) return failover;
        }
        String failure = org.colgram.core.ColgramWarpTunnel.lastFailureReason();
        if (failure == null || failure.isEmpty()) failure = warpUiFailure;
        return failure == null || failure.isEmpty() ? "Выключен" : "Ошибка: " + failure;
    }

    private boolean callsPreference() {
        return MessagesController.getGlobalMainSettings().getBoolean("proxy_enabled_calls", true);
    }

    private void refreshWarpState() {
        AndroidUtilities.runOnUIThread(() -> {
            if (listAdapter != null && getParentActivity() != null) updateRows(true);
            org.colgram.core.ColgramProxyManager.notifyProxySettingsChanged();
        });
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, android.content.Intent data) {
        if (colgramSubscription.onActivityResult(requestCode, resultCode)) return;
        if (requestCode != REQ_WARP_CONSENT) {
            super.onActivityResultFragment(requestCode, resultCode, data);
            return;
        }
        final long token = waitingWarpConsent;
        if (!warpRequested(token)) return;
        if (resultCode == android.app.Activity.RESULT_OK) bringWarpUp();
        else cancelWarpFromProxyScreen();
    }

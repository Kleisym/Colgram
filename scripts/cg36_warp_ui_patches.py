# -*- coding: utf-8 -*-
"""CG36 Final WARP State-Machine & UI Control Patch Helper.

Applies 2-pass idempotent, EOL-preserving fixes to `ProxyListActivity.java` so BOTH
pinned 12.10.6 consolidated builds (`consolidated_applied == True`) and legacy
`patch_proxylist_warp.py` builds receive the complete CG36 WARP UI fixes:
1. Live WARP reconciliation (`ColgramWarpTunnel.verifyLiveState`) on `onResume`,
   periodic visible polling (`colgramRouteRefresh`), and tap handling.
2. Iron button-enabled invariant (`setEnabled(true)`, `setAlpha(1.0f)`) across
   `colgramRefreshBoundRow`, `onBindViewHolder`, payload updates, and attach.
3. Short 250ms debounce (`ColgramWarpState.shouldIgnoreRapidTap`) + unconditional
   cancel/force-stop on tap when active, connecting, reconnecting, or zombie UP
   (`ColgramWarpState.shouldCancelOnTap` + off-queue daemon stop thread so a slow
   connect/register can never lock the toggle).
4. Clean `warpOperationsGate.finish(token)` on all early exits + `engageBypassFailover`
   on failure + accurate `"Переподключение WARP… · нажмите для отмены"` status.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_if_changed(path: str, old_norm: str, new_norm: str, eol: str) -> bool:
    if new_norm == old_norm:
        return False
    out = new_norm.replace("\n", eol)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(out)
    return True


def _patch_variants(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    marker_norm = marker.replace("\r\n", "\n") if marker else ""
    if (marker_norm and marker_norm in norm) or (new_norm and new_norm in norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        if old_norm in norm:
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, old_norm, new_norm, label))
            return _write_if_changed(path, norm, norm.replace(old_norm, new_norm, 1), eol)
    if eol_patch_fn is not None and anchors:
        return bool(eol_patch_fn(path, anchors[0].replace("\r\n", "\n"), new_norm, label))
    raise RuntimeError(f"cg36_warp_ui_patches: missing anchor for {label} in {path}")


def _patch_proxy_list_warp_ui(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "ProxyListActivity.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. Debounce timestamp field + CG41 background verifyLiveState helper & probe cleanup tracking
    changed |= _patch_variants(
        path,
        [
            (
                "    private long warpRouteEpoch = -1L;\n"
                "    private long colgramLastWarpTapMs;\n"
                "    private boolean colgramWarpExternalConfirmed;\n"
                "    private volatile boolean colgramWarpAllowExternalReplace;\n"
                "    private String warpUiFailure;"
            ),
            (
                "    private long warpRouteEpoch = -1L;\n"
                "    private long colgramLastWarpTapMs;\n"
                "    private String warpUiFailure;"
            ),
            (
                "    private long warpRouteEpoch = -1L;\n"
                "    private String warpUiFailure;"
            ),
        ],
        (
            "    private long warpRouteEpoch = -1L;\n"
            "    private long colgramLastWarpTapMs;\n"
            "    private boolean colgramWarpExternalConfirmed;\n"
            "    private volatile boolean colgramWarpAllowExternalReplace;\n"
            "    private String warpUiFailure;\n"
            "    // COLGRAM_CG41_WARP_VERIFY_HELPER = 1\n"
            "    private final java.util.concurrent.atomic.AtomicBoolean colgramWarpVerifyInFlight =\n"
            "            new java.util.concurrent.atomic.AtomicBoolean(false);\n"
            "    private final java.util.Set<org.colgram.core.ColgramLocalTcpFront> colgramActiveProbeFronts =\n"
            "            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());\n"
            "    private final java.util.Set<Runnable> colgramPendingCheckTimeouts =\n"
            "            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());\n"
            "\n"
            "    private void colgramVerifyWarpLiveStateAsync() {\n"
            "        if (!colgramWarpVerifyInFlight.compareAndSet(false, true)) return;\n"
            "        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {\n"
            "            try {\n"
            "                org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());\n"
            "            } catch (Throwable ignored) {\n"
            "            } finally {\n"
            "                colgramWarpVerifyInFlight.set(false);\n"
            "            }\n"
            "        });\n"
            "    }"
        ),
        "ProxyListActivity add colgramLastWarpTapMs, async verifyLiveState helper, and probe cleanup sets (CG36+CG41)",
        marker="// COLGRAM_CG41_WARP_VERIFY_HELPER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. colgramRouteRefresh async live verification + active/reconnecting sync
    changed |= _patch_variants(
        path,
        [
            (
                "        @Override public void run() {\n"
                "            if (getParentActivity() == null || listAdapter == null) return;\n"
                "            // COLGRAM_CG36_WARP_POLL_SYNC = 1\n"
                "            org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());\n"
                "            warpStartPending = warpOperationsGate.isPending()\n"
                "                    && (org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending);\n"
                "            boolean enabled = colgramRemoteProxyEnabled();\n"
                "            boolean proxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();\n"
                "            boolean effectiveProxyOn = enabled || proxyPending;\n"
                "            boolean warpDesired = org.colgram.core.ColgramConfig.isWarpEnabled()\n"
                "                    || warpStartPending\n"
                "                    || org.colgram.core.ColgramWarpTunnel.isUp()\n"
                "                    || org.colgram.core.ColgramWarpTunnel.isReconnecting();"
            ),
            (
                "        @Override public void run() {\n"
                "            if (getParentActivity() == null || listAdapter == null) return;\n"
                "            warpStartPending = warpOperationsGate.isPending()\n"
                "                    && org.colgram.core.ColgramConfig.isWarpEnabled();\n"
                "            boolean enabled = colgramRemoteProxyEnabled();\n"
                "            boolean proxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();\n"
                "            boolean effectiveProxyOn = enabled || proxyPending;\n"
                "            boolean warpDesired = org.colgram.core.ColgramConfig.isWarpEnabled();"
            ),
            (
                "        @Override public void run() {\n"
                "            if (getParentActivity() == null || listAdapter == null) return;\n"
                "            org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());\n"
                "            warpStartPending = warpOperationsGate.isPending()\n"
                "                    && (org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending);\n"
                "            boolean enabled = colgramRemoteProxyEnabled();\n"
                "            boolean proxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();\n"
                "            boolean effectiveProxyOn = enabled || proxyPending;\n"
                "            boolean warpDesired = org.colgram.core.ColgramConfig.isWarpEnabled()\n"
                "                    || warpStartPending\n"
                "                    || org.colgram.core.ColgramWarpTunnel.isUp()\n"
                "                    || org.colgram.core.ColgramWarpTunnel.isReconnecting();"
            ),
        ],
        (
            "        @Override public void run() {\n"
            "            if (getParentActivity() == null || listAdapter == null) return;\n"
            "            // COLGRAM_CG36_WARP_POLL_SYNC = 1\n"
            "            // COLGRAM_CG41_WARP_POLL_ASYNC = 1\n"
            "            colgramVerifyWarpLiveStateAsync();\n"
            "            warpStartPending = warpOperationsGate.isPending()\n"
            "                    && (org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending);\n"
            "            boolean enabled = colgramRemoteProxyEnabled();\n"
            "            boolean proxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();\n"
            "            boolean effectiveProxyOn = enabled || proxyPending;\n"
            "            boolean warpDesired = org.colgram.core.ColgramConfig.isWarpEnabled()\n"
            "                    || warpStartPending\n"
            "                    || org.colgram.core.ColgramWarpTunnel.isUp()\n"
            "                    || org.colgram.core.ColgramWarpTunnel.isReconnecting();"
        ),
        "ProxyListActivity colgramRouteRefresh async live WARP verification (CG36+CG41)",
        marker="// COLGRAM_CG41_WARP_POLL_ASYNC = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. colgramSeedLastRouteState async live verification
    changed |= _patch_variants(
        path,
        [
            (
                "    private void colgramSeedLastRouteState() {\n"
                "        // COLGRAM_CG36_WARP_SEED_SYNC = 1\n"
                "        org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());\n"
                "        colgramLastProxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();\n"
                "        colgramLastWarpDesired = org.colgram.core.ColgramConfig.isWarpEnabled()\n"
                "                || warpStartPending\n"
                "                || org.colgram.core.ColgramWarpTunnel.isUp()\n"
                "                || org.colgram.core.ColgramWarpTunnel.isReconnecting();"
            ),
            (
                "    private void colgramSeedLastRouteState() {\n"
                "        colgramLastProxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();\n"
                "        colgramLastWarpDesired = org.colgram.core.ColgramConfig.isWarpEnabled();"
            ),
            (
                "    private void colgramSeedLastRouteState() {\n"
                "        org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());\n"
                "        colgramLastProxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();\n"
                "        colgramLastWarpDesired = org.colgram.core.ColgramConfig.isWarpEnabled()\n"
                "                || warpStartPending\n"
                "                || org.colgram.core.ColgramWarpTunnel.isUp()\n"
                "                || org.colgram.core.ColgramWarpTunnel.isReconnecting();"
            ),
        ],
        (
            "    private void colgramSeedLastRouteState() {\n"
            "        // COLGRAM_CG36_WARP_SEED_SYNC = 1\n"
            "        // COLGRAM_CG41_WARP_SEED_ASYNC = 1\n"
            "        colgramVerifyWarpLiveStateAsync();\n"
            "        colgramLastProxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();\n"
            "        colgramLastWarpDesired = org.colgram.core.ColgramConfig.isWarpEnabled()\n"
            "                || warpStartPending\n"
            "                || org.colgram.core.ColgramWarpTunnel.isUp()\n"
            "                || org.colgram.core.ColgramWarpTunnel.isReconnecting();"
        ),
        "ProxyListActivity colgramSeedLastRouteState async live WARP sync (CG36+CG41)",
        marker="// COLGRAM_CG41_WARP_SEED_ASYNC = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 4. colgramRefreshBoundRow(warpRow) always enabled + live checked sync
    changed |= _patch_variants(
        path,
        [
            (
                "                    if (warpRow == position) {\n"
                "                        boolean wantChecked = org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending;\n"
                "                        checkCell.setTextAndValueAndCheck(\"Использовать Cloudflare WARP\",\n"
                "                                warpStatusForProxyScreen(), checkCell.isChecked(), true, false);\n"
                "                        if (checkCell.isChecked() != wantChecked) {\n"
                "                            checkCell.setChecked(wantChecked);\n"
                "                        }\n"
                "                        return;\n"
                "                    }"
            ),
            (
                "                    if (warpRow == position) {\n"
                "                        boolean wantChecked = org.colgram.core.ColgramConfig.isWarpEnabled()\n"
                "                                || warpStartPending\n"
                "                                || org.colgram.core.ColgramWarpTunnel.isUp()\n"
                "                                || org.colgram.core.ColgramWarpTunnel.isReconnecting();\n"
                "                        checkCell.setEnabled(true);\n"
                "                        checkCell.setAlpha(1.0f);\n"
                "                        checkCell.setTextAndValueAndCheck(\"Использовать Cloudflare WARP\",\n"
                "                                warpStatusForProxyScreen(), checkCell.isChecked(), true, false);\n"
                "                        if (checkCell.isChecked() != wantChecked) {\n"
                "                            checkCell.setChecked(wantChecked);\n"
                "                        }\n"
                "                        return;\n"
                "                    }"
            ),
        ],
        (
            "                    if (warpRow == position) {\n"
            "                        // COLGRAM_CG36_WARP_ROW_SYNC = 1\n"
            "                        boolean wantChecked = org.colgram.core.ColgramConfig.isWarpEnabled()\n"
            "                                || warpStartPending\n"
            "                                || org.colgram.core.ColgramWarpTunnel.isUp()\n"
            "                                || org.colgram.core.ColgramWarpTunnel.isReconnecting();\n"
            "                        checkCell.setEnabled(true);\n"
            "                        checkCell.setAlpha(1.0f);\n"
            "                        checkCell.setTextAndValueAndCheck(\"Использовать Cloudflare WARP\",\n"
            "                                warpStatusForProxyScreen(), checkCell.isChecked(), true, false);\n"
            "                        if (checkCell.isChecked() != wantChecked) {\n"
            "                            checkCell.setChecked(wantChecked);\n"
            "                        }\n"
            "                        return;\n"
            "                    }"
        ),
        "ProxyListActivity colgramRefreshBoundRow warpRow enabled & live sync (CG36)",
        marker="// COLGRAM_CG36_WARP_ROW_SYNC = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 5. toggleWarpFromProxyScreen + start/cancel/complete/status upgrade
    # Handles both pinned 12.10.6 (with stopSystemDpi + legacy completeWarpAttempt) and updated .inc
    old_pinned_methods = (
        "    private void startWarpFromProxyScreen() {\n"
        "        final android.content.Context source = getContext();\n"
        "        if (source == null || getParentActivity() == null) return;\n"
        "        final android.content.Context context = source.getApplicationContext();\n"
        "        if (!org.colgram.core.ColgramWarpTunnel.isBackendAvailable()) {\n"
        "            ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, \"WARP-бэкенд отсутствует в этой сборке\", true);\n"
        "            return;\n"
        "        }\n"
        "        colgramSubscription.stopForAlternativeRoute(context);\n"
        "        org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(context);\n"
        "        org.colgram.core.ColgramProxyManager.cancelProxySelection();\n"
        "        final long token = warpOperationsGate.begin();\n"
        "        warpRouteEpoch = org.colgram.core.ColgramRouteEpoch.next();\n"
        "        waitingWarpConsent = token;\n"
        "        warpStartPending = true;\n"
        "        warpUiFailure = null;\n"
        "        org.colgram.core.ColgramConfig.setWarpEnabled(true);\n"
        "        org.colgram.core.ColgramWarpTunnel.clearFailure();\n"
        "        refreshWarpState();\n"
        "        warpOperations.execute(() -> {\n"
        "            if (!warpRequested(token)) return;\n"
        "            try {\n"
        "                // MASQUE obtains its own identity in the isolated service. Only WireGuard needs this registration.\n"
        "                if (!org.colgram.core.ColgramMasqueNative.isAvailableForProbe()\n"
        "                        && !org.colgram.core.ColgramWarp.isRegistered()) {\n"
        "                    org.colgram.core.ColgramWarp.register(context);\n"
        "                }\n"
        "                AndroidUtilities.runOnUIThread(() -> {\n"
        "                    if (warpRequested(token)) prepareAndStartWarp();\n"
        "                });\n"
        "            } catch (Throwable failure) {\n"
        "                completeWarpAttempt(token, context, failure.getMessage());\n"
        "            }\n"
        "        });\n"
        "    }\n"
        "\n"
        "    private void cancelWarpFromProxyScreen() {\n"
        "        org.colgram.core.ColgramRouteEpoch.next();\n"
        "        warpOperationsGate.cancel();\n"
        "        waitingWarpConsent = -1L;\n"
        "        warpStartPending = false;\n"
        "        org.colgram.core.ColgramConfig.setWarpEnabled(false);\n"
        "        org.colgram.core.ColgramWarpTunnel.cancelPendingStart();\n"
        "        final android.content.Context source = getContext();\n"
        "        if (source != null) {\n"
        "            final android.content.Context context = source.getApplicationContext();\n"
        "            warpOperations.execute(() -> {\n"
        "                if (!org.colgram.core.ColgramConfig.isWarpEnabled())\n"
        "                    org.colgram.core.ColgramWarpTunnel.bringDown(context);\n"
        "                refreshWarpState();\n"
        "            });\n"
        "        }\n"
        "        refreshWarpState();\n"
        "    }\n"
        "\n"
        "    private void prepareAndStartWarp() {\n"
        "        final long token = waitingWarpConsent;\n"
        "        if (!warpRequested(token)) return;\n"
        "        if (getParentActivity() == null) {\n"
        "            cancelWarpFromProxyScreen();\n"
        "            return;\n"
        "        }\n"
        "        try {\n"
        "            android.content.Intent prepare = android.net.VpnService.prepare(getParentActivity());\n"
        "            if (prepare != null) startActivityForResult(prepare, REQ_WARP_CONSENT);\n"
        "            else bringWarpUp();\n"
        "        } catch (Throwable failure) {\n"
        "            completeWarpAttempt(token, getContext(), failure.getMessage());\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void bringWarpUp() {\n"
        "        final long token = waitingWarpConsent;\n"
        "        final long routeEpoch = warpRouteEpoch;\n"
        "        waitingWarpConsent = -1L;\n"
        "        final android.content.Context source = getContext();\n"
        "        if (source == null || !warpRequested(token)) return;\n"
        "        final android.content.Context context = source.getApplicationContext();\n"
        "        warpOperations.execute(() -> {\n"
        "            if (!warpRequested(token)) return;\n"
        "            String error = null;\n"
        "            try {\n"
        "                ColgramSubscriptionControls.stopStoredProfile(context);\n"
        "                org.colgram.core.ColgramConfig.setAutoProxyEnabled(false);\n"
        "                org.colgram.core.ColgramConfig.setDcRemapEnabled(false);\n"
        "                org.colgram.core.ColgramConfig.setIpv6BypassEnabled(false);\n"
        "                org.colgram.core.ColgramProxyManager.applyDcRemap(false);\n"
        "                org.colgram.core.ColgramProxyManager.disableProxy(context);\n"
        "                if (!warpRequested(token)) return;\n"
        "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch);\n"
        "            } catch (Throwable failure) {\n"
        "                error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();\n"
        "            }\n"
        "            completeWarpAttempt(token, context, error);\n"
        "        });\n"
        "    }\n"
        "\n"
        "    private void completeWarpAttempt(long token, android.content.Context context, String error) {\n"
        "        AndroidUtilities.runOnUIThread(() -> {\n"
        "            if (!warpOperationsGate.isCurrent(token)\n"
        "                    || !org.colgram.core.ColgramRouteEpoch.isCurrent(warpRouteEpoch)) return;\n"
        "            warpOperationsGate.finish(token);\n"
        "            warpStartPending = false;\n"
        "            if (error != null || !org.colgram.core.ColgramWarpTunnel.isUp()) {\n"
        "                org.colgram.core.ColgramConfig.setWarpEnabled(false);\n"
        "                warpUiFailure = error == null ? \"туннель не запущен\" : error;\n"
        "                if (getParentActivity() != null && context != null) {\n"
        "                    ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, \"WARP: \" + warpUiFailure, true);\n"
        "                }\n"
        "            }\n"
        "            refreshWarpState();\n"
        "        });\n"
        "    }\n"
        "\n"
        "    private String warpStatusForProxyScreen() {\n"
        "        if (org.colgram.core.ColgramConfig.isWarpEnabled() && warpOperationsGate.isPending()) {\n"
        "            String stage = org.colgram.core.ColgramWarpMasqueTunnel.startupStage();\n"
        "            if (stage == null) stage = waitingWarpConsent >= 0 ? \"разрешение VPN\" : \"запуск\";\n"
        "            return stage + \" · нажмите для отмены\";\n"
        "        }\n"
        "        if (org.colgram.core.ColgramWarpTunnel.isConnected()) return org.colgram.core.ColgramProxyManager.isTelegramConnected()\n"
        "                ? \"WARP подключён · Telegram доступен\" : \"WARP подключён · ожидаем связь с Telegram\";\n"
        "        if (org.colgram.core.ColgramWarpTunnel.isUp()) return \"подключается\";\n"
        "        String failure = org.colgram.core.ColgramWarpTunnel.lastFailureReason();\n"
        "        if (failure == null || failure.isEmpty()) failure = warpUiFailure;\n"
        "        return failure == null || failure.isEmpty() ? \"выключен\" : \"ошибка: \" + failure;\n"
        "    }"
    )

    new_methods = (
        "    // COLGRAM_CG36_WARP_CONTROLS = 1\n"
        "    private void toggleWarpFromProxyScreen() {\n"
        "        long now = android.os.SystemClock.elapsedRealtime();\n"
        "        if (org.colgram.core.ColgramWarpState.shouldIgnoreRapidTap(colgramLastWarpTapMs, now)) return;\n"
        "        colgramLastWarpTapMs = now;\n"
        "        // COLGRAM_CG41_TOGGLE_VERIFY_ASYNC = 1\n"
        "        colgramVerifyWarpLiveStateAsync();\n"
        "        if (org.colgram.core.ColgramWarpState.shouldCancelOnTap(\n"
        "                org.colgram.core.ColgramConfig.isWarpEnabled(),\n"
        "                warpOperationsGate.isPending() || warpStartPending,\n"
        "                org.colgram.core.ColgramWarpTunnel.isUp(),\n"
        "                org.colgram.core.ColgramWarpTunnel.isReconnecting())) {\n"
        "            cancelWarpFromProxyScreen();\n"
        "        } else {\n"
        "            startWarpFromProxyScreen();\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void startWarpFromProxyScreen() {\n"
        "        final android.content.Context source = getContext();\n"
        "        if (source == null || getParentActivity() == null) return;\n"
        "        final android.content.Context context = source.getApplicationContext();\n"
        "        if (!org.colgram.core.ColgramWarpTunnel.isBackendAvailable()) {\n"
        "            ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, \"WARP-бэкенд отсутствует в этой сборке\", true);\n"
        "            return;\n"
        "        }\n"
        "        colgramSubscription.abandonConsent();\n"
        "        org.colgram.core.ColgramProxyManager.cancelProxySelection();\n"
        "        if (org.colgram.core.ColgramWarpTunnel.isUp() || org.colgram.core.ColgramWarpTunnel.isReconnecting()) {\n"
        "            org.colgram.core.ColgramWarpTunnel.cancelPendingStart();\n"
        "        }\n"
        "        final long token = warpOperationsGate.begin();\n"
        "        warpRouteEpoch = org.colgram.core.ColgramRouteEpoch.next();\n"
        "        waitingWarpConsent = token;\n"
        "        warpStartPending = true;\n"
        "        warpUiFailure = null;\n"
        "        org.colgram.core.ColgramConfig.setWarpEnabled(true);\n"
        "        org.colgram.core.ColgramWarpTunnel.clearFailure();\n"
        "        refreshWarpState();\n"
        "        warpOperations.execute(() -> {\n"
        "            if (!warpRequested(token)) {\n"
        "                warpOperationsGate.finish(token);\n"
        "                return;\n"
        "            }\n"
        "            try {\n"
        "                // colgram-cg54-warp-start-bg-teardown\n"
        "                colgramSubscription.stopForAlternativeRoute(context);\n"
        "                org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(context);\n"
        "                if (!warpRequested(token)) {\n"
        "                    warpOperationsGate.finish(token);\n"
        "                    return;\n"
        "                }\n"
        "                // MASQUE obtains its own identity in the isolated service. Only WireGuard needs this registration.\n"
        "                if (!org.colgram.core.ColgramMasqueNative.isAvailableForProbe()\n"
        "                        && !org.colgram.core.ColgramWarp.isRegistered()) {\n"
        "                    org.colgram.core.ColgramWarp.register(context);\n"
        "                }\n"
        "                AndroidUtilities.runOnUIThread(() -> {\n"
        "                    if (warpRequested(token)) prepareAndStartWarp();\n"
        "                    else {\n"
        "                        warpOperationsGate.finish(token);\n"
        "                        warpStartPending = false;\n"
        "                    }\n"
        "                });\n"
        "            } catch (Throwable failure) {\n"
        "                completeWarpAttempt(token, context, failure.getMessage());\n"
        "            }\n"
        "        });\n"
        "    }\n"
        "\n"
        "    private void cancelWarpFromProxyScreen() {\n"
        "        final long stopEpoch = org.colgram.core.ColgramRouteEpoch.next();\n"
        "        warpOperationsGate.cancel();\n"
        "        waitingWarpConsent = -1L;\n"
        "        warpStartPending = false;\n"
        "        warpUiFailure = null;\n"
        "        org.colgram.core.ColgramConfig.setWarpEnabled(false);\n"
        "        org.colgram.core.ColgramWarpTunnel.cancelPendingStart();\n"
        "        final android.content.Context source = getContext();\n"
        "        if (source != null) {\n"
        "            final android.content.Context context = source.getApplicationContext();\n"
        "            Thread stopThread = new Thread(() -> {\n"
        "                // colgram-cg54-cancel-epoch-guard\n"
        "                if (org.colgram.core.ColgramRouteEpoch.isCurrent(stopEpoch)\n"
        "                        && !org.colgram.core.ColgramConfig.isWarpEnabled()) {\n"
        "                    org.colgram.core.ColgramWarpTunnel.stop(context);\n"
        "                    if (org.colgram.core.ColgramRouteEpoch.isCurrent(stopEpoch)) {\n"
        "                        org.colgram.core.ColgramProxyManager.ensureLocalBaseRoute(context);\n"
        "                    }\n"
        "                }\n"
        "                refreshWarpState();\n"
        "            }, \"colgram-warp-cancel\");\n"
        "            stopThread.setDaemon(true);\n"
        "            stopThread.start();\n"
        "        }\n"
        "        refreshWarpState();\n"
        "    }\n"
        "\n"
        "    private void prepareAndStartWarp() {\n"
        "        final long token = waitingWarpConsent;\n"
        "        if (!warpRequested(token)) {\n"
        "            warpOperationsGate.finish(token);\n"
        "            warpStartPending = false;\n"
        "            return;\n"
        "        }\n"
        "        if (getParentActivity() == null) {\n"
        "            cancelWarpFromProxyScreen();\n"
        "            return;\n"
        "        }\n"
        "        try {\n"
        "            android.content.Intent prepare = android.net.VpnService.prepare(getParentActivity());\n"
        "            if (prepare != null) startActivityForResult(prepare, REQ_WARP_CONSENT);\n"
        "            else bringWarpUp();\n"
        "        } catch (Throwable failure) {\n"
        "            completeWarpAttempt(token, getContext(), failure.getMessage());\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void bringWarpUp() {\n"
        "        final long token = waitingWarpConsent;\n"
        "        final long routeEpoch = warpRouteEpoch;\n"
        "        waitingWarpConsent = -1L;\n"
        "        final android.content.Context source = getContext();\n"
        "        if (source == null || !warpRequested(token)) {\n"
        "            warpOperationsGate.finish(token);\n"
        "            warpStartPending = false;\n"
        "            return;\n"
        "        }\n"
        "        final android.content.Context context = source.getApplicationContext();\n"
        "        warpOperations.execute(() -> {\n"
        "            if (!warpRequested(token)) {\n"
        "                warpOperationsGate.finish(token);\n"
        "                return;\n"
        "            }\n"
        "            boolean prevAutoProxy = org.colgram.core.ColgramConfig.isAutoProxyEnabled();\n"
        "            boolean prevDcRemap = org.colgram.core.ColgramConfig.isDcRemapEnabled();\n"
        "            boolean prevIpv6Bypass = org.colgram.core.ColgramConfig.isIpv6BypassEnabled();\n"
        "            String error = null;\n"
        "            try {\n"
        "                ColgramSubscriptionControls.stopStoredProfile(context);\n"
        "                org.colgram.core.ColgramConfig.setAutoProxyEnabled(false);\n"
        "                org.colgram.core.ColgramConfig.setDcRemapEnabled(false);\n"
        "                org.colgram.core.ColgramConfig.setIpv6BypassEnabled(false);\n"
        "                org.colgram.core.ColgramProxyManager.applyDcRemap(false);\n"
        "                // COLGRAM_CG40_WARP_DIRECT_TUN = 1\n"
        "                // colgram-cg54-disable-proxy-sync\n"
        "                org.colgram.core.ColgramProxyManager.disableProxySync(context);\n"
        "                if (!warpRequested(token)) {\n"
        "                    warpOperationsGate.finish(token);\n"
        "                    return;\n"
        "                }\n"
        "                // COLGRAM_CG36_WARP_EXPLICIT_START = 1\n"
        "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch, true);\n"
        "                if (org.colgram.core.ColgramWarpTunnel.isUp() && warpRequested(token)) {\n"
        "                    org.colgram.core.ColgramProxyManager.onOverlayTransportChanged(context, routeEpoch);\n"
        "                }\n"
        "            } catch (Throwable failure) {\n"
        "                error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();\n"
        "            }\n"
        "            if (error != null || !org.colgram.core.ColgramWarpTunnel.isUp()) {\n"
        "                // COLGRAM_CG41_RESTORE_BYPASS_ON_WARP_FAIL = 1\n"
        "                if (prevAutoProxy) org.colgram.core.ColgramConfig.setAutoProxyEnabled(true);\n"
        "                if (prevDcRemap) {\n"
        "                    org.colgram.core.ColgramConfig.setDcRemapEnabled(true);\n"
        "                    org.colgram.core.ColgramProxyManager.applyDcRemap(true);\n"
        "                }\n"
        "                if (prevIpv6Bypass) org.colgram.core.ColgramConfig.setIpv6BypassEnabled(true);\n"
        "            }\n"
        "            completeWarpAttempt(token, context, error);\n"
        "        });\n"
        "    }\n"
        "\n"
        "    private void completeWarpAttempt(long token, android.content.Context context, String error) {\n"
        "        AndroidUtilities.runOnUIThread(() -> {\n"
        "            boolean currentToken = warpOperationsGate.isCurrent(token);\n"
        "            warpOperationsGate.finish(token);\n"
        "            if (!currentToken || !org.colgram.core.ColgramRouteEpoch.isCurrent(warpRouteEpoch)) {\n"
        "                if (currentToken) warpStartPending = false;\n"
        "                refreshWarpState();\n"
        "                return;\n"
        "            }\n"
        "            warpStartPending = false;\n"
        "            if (error != null || !org.colgram.core.ColgramWarpTunnel.isUp()) {\n"
        "                // COLGRAM_CG36_WARP_NO_AUTO_RECOVER = 1\n"
        "                org.colgram.core.ColgramWarpTunnel.engageBypassFailover(context, error, false);\n"
        "                warpUiFailure = org.colgram.core.ColgramWarpTunnel.failoverStatus();\n"
        "                if (warpUiFailure == null || warpUiFailure.isEmpty()) {\n"
        "                    warpUiFailure = error == null ? \"туннель не запущен · работает авто-обход\" : error;\n"
        "                }\n"
        "                if (getParentActivity() != null && context != null) {\n"
        "                    ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, warpUiFailure, false);\n"
        "                }\n"
        "            }\n"
        "            refreshWarpState();\n"
        "        });\n"
        "    }\n"
        "\n"
        "    private String warpStatusForProxyScreen() {\n"
        "        if (org.colgram.core.ColgramWarpTunnel.isReconnecting()) {\n"
        "            String stage = org.colgram.core.ColgramWarpMasqueTunnel.startupStage();\n"
        "            if (stage == null || stage.isEmpty()) stage = \"Переподключение WARP…\";\n"
        "            return stage + \" · нажмите для отмены\";\n"
        "        }\n"
        "        // colgram-cg54-warp-status-copy\n"
        "        if ((org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending) && warpOperationsGate.isPending()) {\n"
        "            String stage = org.colgram.core.ColgramWarpMasqueTunnel.startupStage();\n"
        "            if (stage == null) stage = waitingWarpConsent >= 0 ? \"Разрешение VPN\" : \"Запуск\";\n"
        "            return stage + \" · нажмите для отмены\";\n"
        "        }\n"
        "        if (org.colgram.core.ColgramWarpTunnel.isConnected()) return org.colgram.core.ColgramProxyManager.isTelegramConnected()\n"
        "                ? \"WARP подключён · Telegram доступен\" : \"WARP подключён · ожидаем связь с Telegram\";\n"
        "        if (org.colgram.core.ColgramWarpTunnel.isUp()) return \"Подключается · нажмите для отмены\";\n"
        "        if (org.colgram.core.ColgramWarpTunnel.isFailoverBypassActive()) {\n"
        "            String failover = org.colgram.core.ColgramWarpTunnel.failoverStatus();\n"
        "            if (failover != null && !failover.isEmpty()) return failover;\n"
        "        }\n"
        "        String failure = org.colgram.core.ColgramWarpTunnel.lastFailureReason();\n"
        "        if (failure == null || failure.isEmpty()) failure = warpUiFailure;\n"
        "        return failure == null || failure.isEmpty() ? \"Выключен\" : \"Ошибка: \" + failure;\n"
        "    }"
    )

    # Also match already-updated .inc variant (which doesn't have stopSystemDpi inside startWarpFromProxyScreen)
    norm_now, _ = _read_norm(path)
    if "private void toggleWarpFromProxyScreen()" not in norm_now:
        changed |= _patch_variants(
            path,
            [old_pinned_methods],
            new_methods,
            "ProxyListActivity upgrade WARP start/cancel/complete/status controls (CG36)",
            marker="// COLGRAM_CG36_WARP_CONTROLS = 1",
            eol_patch_fn=eol_patch_fn,
        )

    norm_now, _ = _read_norm(path)
    if "org.colgram.core.ColgramWarpTunnel.engageBypassFailover(context, error, true);" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "            if (error != null || !org.colgram.core.ColgramWarpTunnel.isUp()) {\n"
                    "                org.colgram.core.ColgramWarpTunnel.engageBypassFailover(context, error, true);"
                ),
            ],
            (
                "            if (error != null || !org.colgram.core.ColgramWarpTunnel.isUp()) {\n"
                "                // COLGRAM_CG36_WARP_NO_AUTO_RECOVER = 1\n"
                "                org.colgram.core.ColgramWarpTunnel.engageBypassFailover(context, error, false);"
            ),
            "ProxyListActivity completeWarpAttempt disable autoRecover on UI failure",
            marker="// COLGRAM_CG36_WARP_NO_AUTO_RECOVER = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 6. Click handler for warpRow
    changed |= _patch_variants(
        path,
        [
            (
                "            } else if (position == warpRow) {\n"
                "                if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending())\n"
                "                    cancelWarpFromProxyScreen();\n"
                "                else startWarpFromProxyScreen();"
            ),
        ],
        (
            "            } else if (position == warpRow) {\n"
            "                // COLGRAM_CG36_WARP_CLICK = 1\n"
            "                toggleWarpFromProxyScreen();"
        ),
        "ProxyListActivity wire warpRow tap to toggleWarpFromProxyScreen (CG36)",
        marker="// COLGRAM_CG36_WARP_CLICK = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 7. onBindViewHolder for warpRow
    changed |= _patch_variants(
        path,
        [
            (
                "                    } else if (position == warpRow) {\n"
                "                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.msg_speed);\n"
                "                        checkCell.setTextAndValueAndCheck(\"Использовать Cloudflare WARP\", warpStatusForProxyScreen(),\n"
                "                                org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending, true, false);"
            ),
            (
                "                    } else if (position == warpRow) {\n"
                "                        checkCell.setTextAndValueAndCheck(\"Использовать Cloudflare WARP\", warpStatusForProxyScreen(),\n"
                "                                org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending, true, false);"
            ),
        ],
        (
            "                    } else if (position == warpRow) {\n"
            "                        // COLGRAM_CG36_WARP_BIND = 1\n"
            "                        checkCell.setEnabled(true);\n"
            "                        checkCell.setAlpha(1.0f);\n"
            "                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.msg_speed);\n"
            "                        boolean warpActiveRow = org.colgram.core.ColgramConfig.isWarpEnabled()\n"
            "                                || warpStartPending\n"
            "                                || org.colgram.core.ColgramWarpTunnel.isUp()\n"
            "                                || org.colgram.core.ColgramWarpTunnel.isReconnecting();\n"
            "                        checkCell.setTextAndValueAndCheck(\"Использовать Cloudflare WARP\", warpStatusForProxyScreen(),\n"
            "                                warpActiveRow, true, false);"
        ),
        "ProxyListActivity onBindViewHolder warpRow enabled & live sync (CG36)",
        marker="// COLGRAM_CG36_WARP_BIND = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 8. onBindViewHolder payloads for warpRow
    norm_now, _ = _read_norm(path)
    if "// COLGRAM_CG34_SYSVPN_PAYLOAD = 1" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "                } else if (position == warpRow) {\n"
                    "                    checkCell.setChecked(org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending);\n"
                    "                } else if (position == colgramSystemDpiRow) {\n"
                    "                    // COLGRAM_CG34_SYSVPN_PAYLOAD = 1"
                ),
            ],
            (
                "                } else if (position == warpRow) {\n"
                "                    // COLGRAM_CG36_WARP_PAYLOAD = 1\n"
                "                    checkCell.setEnabled(true);\n"
                "                    checkCell.setAlpha(1.0f);\n"
                "                    checkCell.setChecked(org.colgram.core.ColgramConfig.isWarpEnabled()\n"
                "                            || warpStartPending\n"
                "                            || org.colgram.core.ColgramWarpTunnel.isUp()\n"
                "                            || org.colgram.core.ColgramWarpTunnel.isReconnecting());\n"
                "                } else if (position == colgramSystemDpiRow) {\n"
                "                    // COLGRAM_CG34_SYSVPN_PAYLOAD = 1"
            ),
            "ProxyListActivity payload warpRow enabled & live sync (CG36)",
            marker="// COLGRAM_CG36_WARP_PAYLOAD = 1",
            eol_patch_fn=eol_patch_fn,
        )
    else:
        changed |= _patch_variants(
            path,
            [
                (
                    "                } else if (position == warpRow) {\n"
                    "                    checkCell.setChecked(org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending);\n"
                    "                } else if (position == rotationRow) {\n"
                    "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                    "                }\n"
                    "            } else {\n"
                    "                super.onBindViewHolder(holder, position, payloads);"
                ),
            ],
            (
                "                } else if (position == warpRow) {\n"
                "                    // COLGRAM_CG36_WARP_PAYLOAD = 1\n"
                "                    checkCell.setEnabled(true);\n"
                "                    checkCell.setAlpha(1.0f);\n"
                "                    checkCell.setChecked(org.colgram.core.ColgramConfig.isWarpEnabled()\n"
                "                            || warpStartPending\n"
                "                            || org.colgram.core.ColgramWarpTunnel.isUp()\n"
                "                            || org.colgram.core.ColgramWarpTunnel.isReconnecting());\n"
                "                } else if (position == rotationRow) {\n"
                "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                "                }\n"
                "            } else {\n"
                "                super.onBindViewHolder(holder, position, payloads);"
            ),
            "ProxyListActivity payload warpRow enabled & live sync legacy (CG36)",
            marker="// COLGRAM_CG36_WARP_PAYLOAD = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 9. onViewAttachedToWindow for warpRow
    norm_now, _ = _read_norm(path)
    if "// COLGRAM_CG34_SYSVPN_ATTACH = 1" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "                } else if (position == warpRow) {\n"
                    "                    checkCell.setChecked(org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending);\n"
                    "                } else if (position == colgramSystemDpiRow) {\n"
                    "                    // COLGRAM_CG34_SYSVPN_ATTACH = 1"
                ),
            ],
            (
                "                } else if (position == warpRow) {\n"
                "                    // COLGRAM_CG36_WARP_ATTACH = 1\n"
                "                    checkCell.setEnabled(true);\n"
                "                    checkCell.setAlpha(1.0f);\n"
                "                    checkCell.setChecked(org.colgram.core.ColgramConfig.isWarpEnabled()\n"
                "                            || warpStartPending\n"
                "                            || org.colgram.core.ColgramWarpTunnel.isUp()\n"
                "                            || org.colgram.core.ColgramWarpTunnel.isReconnecting());\n"
                "                } else if (position == colgramSystemDpiRow) {\n"
                "                    // COLGRAM_CG34_SYSVPN_ATTACH = 1"
            ),
            "ProxyListActivity onViewAttachedToWindow warpRow enabled & live sync (CG36)",
            marker="// COLGRAM_CG36_WARP_ATTACH = 1",
            eol_patch_fn=eol_patch_fn,
        )
    else:
        changed |= _patch_variants(
            path,
            [
                (
                    "                } else if (position == warpRow) {\n"
                    "                    checkCell.setChecked(org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending);\n"
                    "                } else if (position == rotationRow) {\n"
                    "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                    "                }\n"
                    "            }\n"
                    "        }"
                ),
            ],
            (
                "                } else if (position == warpRow) {\n"
                "                    // COLGRAM_CG36_WARP_ATTACH = 1\n"
                "                    checkCell.setEnabled(true);\n"
                "                    checkCell.setAlpha(1.0f);\n"
                "                    checkCell.setChecked(org.colgram.core.ColgramConfig.isWarpEnabled()\n"
                "                            || warpStartPending\n"
                "                            || org.colgram.core.ColgramWarpTunnel.isUp()\n"
                "                            || org.colgram.core.ColgramWarpTunnel.isReconnecting());\n"
                "                } else if (position == rotationRow) {\n"
                "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                "                }\n"
                "            }\n"
                "        }"
            ),
            "ProxyListActivity onViewAttachedToWindow warpRow enabled & live sync legacy (CG36)",
            marker="// COLGRAM_CG36_WARP_ATTACH = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 10. CG40 WARP direct-TUN detach + CG41 bypass-flag restore on bringWarpUp failure + async toggle verify
    changed |= _patch_variants(
        path,
        [
            (
                "        colgramLastWarpTapMs = now;\n"
                "        org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());\n"
                "        if (org.colgram.core.ColgramWarpState.shouldCancelOnTap("
            ),
        ],
        (
            "        colgramLastWarpTapMs = now;\n"
            "        // COLGRAM_CG41_TOGGLE_VERIFY_ASYNC = 1\n"
            "        colgramVerifyWarpLiveStateAsync();\n"
            "        if (org.colgram.core.ColgramWarpState.shouldCancelOnTap("
        ),
        "ProxyListActivity toggleWarpFromProxyScreen offload verifyLiveState off UI thread (CG41)",
        marker="// COLGRAM_CG41_TOGGLE_VERIFY_ASYNC = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_variants(
        path,
        [
            (
                "            String error = null;\n"
                "            try {\n"
                "                ColgramSubscriptionControls.stopStoredProfile(context);\n"
                "                org.colgram.core.ColgramConfig.setAutoProxyEnabled(false);\n"
                "                org.colgram.core.ColgramConfig.setDcRemapEnabled(false);\n"
                "                org.colgram.core.ColgramConfig.setIpv6BypassEnabled(false);\n"
                "                org.colgram.core.ColgramProxyManager.applyDcRemap(false);\n"
                "                // COLGRAM_CG40_WARP_DIRECT_TUN = 1\n"
                "                org.colgram.core.ColgramProxyManager.disableProxy(context);\n"
                "                if (!warpRequested(token)) {\n"
                "                    warpOperationsGate.finish(token);\n"
                "                    return;\n"
                "                }\n"
                "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch);\n"
                "                if (org.colgram.core.ColgramWarpTunnel.isUp() && warpRequested(token)) {\n"
                "                    org.colgram.core.ColgramProxyManager.onOverlayTransportChanged(context, routeEpoch);\n"
                "                }\n"
                "            } catch (Throwable failure) {\n"
                "                error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();\n"
                "            }\n"
                "            completeWarpAttempt(token, context, error);"
            ),
            (
                "            String error = null;\n"
                "            try {\n"
                "                ColgramSubscriptionControls.stopStoredProfile(context);\n"
                "                org.colgram.core.ColgramConfig.setAutoProxyEnabled(false);\n"
                "                org.colgram.core.ColgramConfig.setDcRemapEnabled(false);\n"
                "                org.colgram.core.ColgramConfig.setIpv6BypassEnabled(false);\n"
                "                org.colgram.core.ColgramProxyManager.applyDcRemap(false);\n"
                "                // colgram-cg54-disable-proxy-sync\n"
                "                org.colgram.core.ColgramProxyManager.disableProxySync(context);\n"
                "                if (!warpRequested(token)) {\n"
                "                    warpOperationsGate.finish(token);\n"
                "                    return;\n"
                "                }\n"
                "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch, true);\n"
                "            } catch (Throwable failure) {\n"
                "                error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();\n"
                "            }\n"
                "            completeWarpAttempt(token, context, error);"
            ),
            (
                "            String error = null;\n"
                "            try {\n"
                "                ColgramSubscriptionControls.stopStoredProfile(context);\n"
                "                org.colgram.core.ColgramConfig.setAutoProxyEnabled(false);\n"
                "                org.colgram.core.ColgramConfig.setDcRemapEnabled(false);\n"
                "                org.colgram.core.ColgramConfig.setIpv6BypassEnabled(false);\n"
                "                org.colgram.core.ColgramProxyManager.applyDcRemap(false);\n"
                "                // colgram-cg54-disable-proxy-sync\n"
                "                org.colgram.core.ColgramProxyManager.disableProxySync(context);\n"
                "                if (!warpRequested(token)) {\n"
                "                    warpOperationsGate.finish(token);\n"
                "                    return;\n"
                "                }\n"
                "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch);\n"
                "            } catch (Throwable failure) {\n"
                "                error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();\n"
                "            }\n"
                "            completeWarpAttempt(token, context, error);"
            ),
            (
                "            String error = null;\n"
                "            try {\n"
                "                ColgramSubscriptionControls.stopStoredProfile(context);\n"
                "                org.colgram.core.ColgramConfig.setAutoProxyEnabled(false);\n"
                "                org.colgram.core.ColgramConfig.setDcRemapEnabled(false);\n"
                "                org.colgram.core.ColgramConfig.setIpv6BypassEnabled(false);\n"
                "                org.colgram.core.ColgramProxyManager.applyDcRemap(false);\n"
                "                org.colgram.core.ColgramProxyManager.disableProxy(context);\n"
                "                if (!warpRequested(token)) {\n"
                "                    warpOperationsGate.finish(token);\n"
                "                    return;\n"
                "                }\n"
                "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch);\n"
                "            } catch (Throwable failure) {\n"
                "                error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();\n"
                "            }\n"
                "            completeWarpAttempt(token, context, error);"
            ),
        ],
        (
            "            boolean prevAutoProxy = org.colgram.core.ColgramConfig.isAutoProxyEnabled();\n"
            "            boolean prevDcRemap = org.colgram.core.ColgramConfig.isDcRemapEnabled();\n"
            "            boolean prevIpv6Bypass = org.colgram.core.ColgramConfig.isIpv6BypassEnabled();\n"
            "            String error = null;\n"
            "            try {\n"
            "                ColgramSubscriptionControls.stopStoredProfile(context);\n"
            "                org.colgram.core.ColgramConfig.setAutoProxyEnabled(false);\n"
            "                org.colgram.core.ColgramConfig.setDcRemapEnabled(false);\n"
            "                org.colgram.core.ColgramConfig.setIpv6BypassEnabled(false);\n"
            "                org.colgram.core.ColgramProxyManager.applyDcRemap(false);\n"
            "                // COLGRAM_CG40_WARP_DIRECT_TUN = 1\n"
            "                org.colgram.core.ColgramProxyManager.disableProxy(context);\n"
            "                if (!warpRequested(token)) {\n"
            "                    warpOperationsGate.finish(token);\n"
            "                    return;\n"
            "                }\n"
            "                // COLGRAM_CG36_WARP_EXPLICIT_START = 1\n"
            "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch, true);\n"
            "                if (org.colgram.core.ColgramWarpTunnel.isUp() && warpRequested(token)) {\n"
            "                    org.colgram.core.ColgramProxyManager.onOverlayTransportChanged(context, routeEpoch);\n"
            "                }\n"
            "            } catch (Throwable failure) {\n"
            "                error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();\n"
            "            }\n"
            "            if (error != null || !org.colgram.core.ColgramWarpTunnel.isUp()) {\n"
            "                // COLGRAM_CG41_RESTORE_BYPASS_ON_WARP_FAIL = 1\n"
            "                if (prevAutoProxy) org.colgram.core.ColgramConfig.setAutoProxyEnabled(true);\n"
            "                if (prevDcRemap) {\n"
            "                    org.colgram.core.ColgramConfig.setDcRemapEnabled(true);\n"
            "                    org.colgram.core.ColgramProxyManager.applyDcRemap(true);\n"
            "                }\n"
            "                if (prevIpv6Bypass) org.colgram.core.ColgramConfig.setIpv6BypassEnabled(true);\n"
            "            }\n"
            "            completeWarpAttempt(token, context, error);"
        ),
        "ProxyListActivity WARP direct-TUN detach & bypass-flag restore on bringWarpUp failure (CG40+CG41)",
        marker="// COLGRAM_CG41_RESTORE_BYPASS_ON_WARP_FAIL = 1",
        eol_patch_fn=eol_patch_fn,
    )

    norm_now, _ = _read_norm(path)
    if "org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch);" in norm_now:
        changed |= _patch_variants(
            path,
            [
                "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch);\n",
            ],
            (
                "                // COLGRAM_CG36_WARP_EXPLICIT_START = 1\n"
                "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch, true);\n"
            ),
            "ProxyListActivity pass explicitUserStart=true to ColgramWarpTunnel.bringUp",
            marker="// COLGRAM_CG36_WARP_EXPLICIT_START = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 11. CG41: Fix colgramRefreshBoundRow(colgramTelemetryRow) so LiveTelemetryCardView.refreshTelemetry() runs
    norm_now, _ = _read_norm(path)
    if "LiveTelemetryCardView" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "    private void colgramRefreshBoundRow(int position) {\n"
                    "        if (position < 0 || listAdapter == null) return;\n"
                    "        if (listAdapter.getItemViewType(position) == 8) return;\n"
                    "        if (listView != null) {\n"
                    "            RecyclerView.ViewHolder holder = listView.findViewHolderForAdapterPosition(position);\n"
                    "            if (holder != null) {\n"
                    "                if (holder.itemView instanceof ColgramUiKit.LiveTelemetryCardView) {\n"
                    "                    return;\n"
                    "                }"
                ),
            ],
            (
                "    private void colgramRefreshBoundRow(int position) {\n"
                "        if (position < 0 || listAdapter == null) return;\n"
                "        // COLGRAM_CG41_TELEMETRY_REFRESH = 1\n"
                "        if (listView != null) {\n"
                "            RecyclerView.ViewHolder holder = listView.findViewHolderForAdapterPosition(position);\n"
                "            if (holder != null) {\n"
                "                if (holder.itemView instanceof ColgramUiKit.LiveTelemetryCardView) {\n"
                "                    ((ColgramUiKit.LiveTelemetryCardView) holder.itemView).refreshTelemetry();\n"
                "                    return;\n"
                "                }"
            ),
            "ProxyListActivity colgramRefreshBoundRow invoke LiveTelemetryCardView.refreshTelemetry() (CG41)",
            marker="// COLGRAM_CG41_TELEMETRY_REFRESH = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            path,
            [
                (
                    "                listAdapter.onBindViewHolder(holder, position);\n"
                    "                holder.itemView.requestLayout();\n"
                    "                return;\n"
                    "            }\n"
                    "        }\n"
                    "        listAdapter.notifyItemChanged(position);\n"
                    "    }"
                ),
            ],
            (
                "                listAdapter.onBindViewHolder(holder, position);\n"
                "                holder.itemView.requestLayout();\n"
                "                return;\n"
                "            }\n"
                "        }\n"
                "        // COLGRAM_CG41_TELEMETRY_UNBOUND_GUARD = 1\n"
                "        if (listAdapter.getItemViewType(position) == 8) return;\n"
                "        listAdapter.notifyItemChanged(position);\n"
                "    }"
            ),
            "ProxyListActivity colgramRefreshBoundRow skip notifyItemChanged for unbound telemetry card (CG41)",
            marker="// COLGRAM_CG41_TELEMETRY_UNBOUND_GUARD = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 12. CG41: Include external system VPN in HeroBannerCell status resolution so Hero & Telemetry never contradict
    norm_now, _ = _read_norm(path)
    if "HeroBannerCell" in norm_now and "unifiedUserStatus(" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "                    boolean subUp = colgramSubscription.canDisconnect();\n"
                    "                    boolean userProxyUp = useProxySettings && SharedConfig.currentProxy != null;\n"
                    "                    String pill = org.colgram.core.ColgramDpiBypass.unifiedUserStatus(\n"
                    "                            sysWideUp, subUp, warpUp, userProxyUp);\n"
                    "                    int accent;\n"
                    "                    int badgeIcon;\n"
                    "                    String subtitle;\n"
                    "                    if (warpUp) {\n"
                    "                        accent = ColgramMenuChrome.COLOR_EMERALD;\n"
                    "                        badgeIcon = R.drawable.outline_shield_check;\n"
                    "                        subtitle = \"Cloudflare WARP активен поверх локального слоя\";\n"
                    "                    } else if (subUp) {\n"
                    "                        accent = ColgramMenuChrome.COLOR_CYAN;\n"
                    "                        badgeIcon = R.drawable.settings_data;\n"
                    "                        subtitle = colgramSubscription.statusLine();\n"
                    "                    } else if (userProxyUp) {"
                ),
            ],
            (
                "                    // COLGRAM_CG41_HERO_EXTERNAL_VPN = 1\n"
                "                    boolean subUp = colgramSubscription.canDisconnect();\n"
                "                    boolean externalVpn = subUp\n"
                "                            || (getContext() != null && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(getContext()));\n"
                "                    boolean userProxyUp = useProxySettings && SharedConfig.currentProxy != null;\n"
                "                    String pill = org.colgram.core.ColgramDpiBypass.unifiedUserStatus(\n"
                "                            sysWideUp, externalVpn, warpUp, userProxyUp);\n"
                "                    int accent;\n"
                "                    int badgeIcon;\n"
                "                    String subtitle;\n"
                "                    if (warpUp) {\n"
                "                        accent = ColgramMenuChrome.COLOR_EMERALD;\n"
                "                        badgeIcon = R.drawable.outline_shield_check;\n"
                "                        subtitle = \"Cloudflare WARP активен поверх локального слоя\";\n"
                "                    } else if (subUp) {\n"
                "                        accent = ColgramMenuChrome.COLOR_CYAN;\n"
                "                        badgeIcon = R.drawable.settings_data;\n"
                "                        subtitle = colgramSubscription.statusLine();\n"
                "                    } else if (externalVpn) {\n"
                "                        accent = ColgramMenuChrome.COLOR_CYAN;\n"
                "                        badgeIcon = R.drawable.outline_shield_check;\n"
                "                        subtitle = \"Внешний VPN активен · прямое подключение поверх VPN\";\n"
                "                    } else if (userProxyUp) {"
            ),
            "ProxyListActivity HeroBannerCell include external system VPN in unifiedUserStatus (CG41)",
            marker="// COLGRAM_CG41_HERO_EXTERNAL_VPN = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 13. CG41: Clean up in-flight ColgramLocalTcpFront & pending proxy check timeout runnables on onFragmentDestroy
    changed |= _patch_variants(
        path,
        [
            (
                "    @Override\n"
                "    public void onFragmentDestroy() {\n"
                "        colgramRouteHandler.removeCallbacks(colgramRouteRefresh);\n"
                "        colgramSubscription.abandonConsent();\n"
                "        if (waitingWarpConsent >= 0 && warpRequested(waitingWarpConsent)) cancelWarpFromProxyScreen();"
            ),
        ],
        (
            "    @Override\n"
            "    public void onFragmentDestroy() {\n"
            "        colgramRouteHandler.removeCallbacks(colgramRouteRefresh);\n"
            "        // COLGRAM_CG41_DESTROY_PROBE_CLEANUP = 1\n"
            "        for (Runnable r : colgramPendingCheckTimeouts) {\n"
            "            AndroidUtilities.cancelRunOnUIThread(r);\n"
            "        }\n"
            "        colgramPendingCheckTimeouts.clear();\n"
            "        for (org.colgram.core.ColgramLocalTcpFront f : colgramActiveProbeFronts) {\n"
            "            try { f.close(); } catch (Throwable ignored) {}\n"
            "        }\n"
            "        colgramActiveProbeFronts.clear();\n"
            "        colgramSubscription.abandonConsent();\n"
            "        if (waitingWarpConsent >= 0 && warpRequested(waitingWarpConsent)) cancelWarpFromProxyScreen();"
        ),
        "ProxyListActivity cancel pending check timeouts & close active probe fronts in onFragmentDestroy (CG41)",
        marker="// COLGRAM_CG41_DESTROY_PROBE_CLEANUP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    norm_now, _ = _read_norm(path)
    if "colgramFinishOrRetryProxyCheck" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "            final Runnable timeout = () -> {\n"
                    "                if (!completed.compareAndSet(false, true)) {\n"
                    "                    return;\n"
                    "                }\n"
                    "                colgramFinishOrRetryProxyCheck(proxyInfo, -1);\n"
                    "            };\n"
                    "            AndroidUtilities.runOnUIThread(timeout, STOCK_PROXY_CHECK_TIMEOUT_MS);\n"
                    "            ConnectionsManager.getInstance(currentAccount).checkProxy(proxyInfo.settings, time -> AndroidUtilities.runOnUIThread(() -> {\n"
                    "                if (!completed.compareAndSet(false, true)) {\n"
                    "                    return;\n"
                    "                }\n"
                    "                AndroidUtilities.cancelRunOnUIThread(timeout);\n"
                    "                colgramFinishOrRetryProxyCheck(proxyInfo, time);\n"
                    "            }));"
                ),
            ],
            (
                "            // COLGRAM_CG41_TRACK_CHECK_TIMEOUTS = 1\n"
                "            final Runnable[] timeoutRef = new Runnable[1];\n"
                "            final Runnable timeout = () -> {\n"
                "                colgramPendingCheckTimeouts.remove(timeoutRef[0]);\n"
                "                if (!completed.compareAndSet(false, true)) {\n"
                "                    return;\n"
                "                }\n"
                "                colgramFinishOrRetryProxyCheck(proxyInfo, -1);\n"
                "            };\n"
                "            timeoutRef[0] = timeout;\n"
                "            colgramPendingCheckTimeouts.add(timeout);\n"
                "            AndroidUtilities.runOnUIThread(timeout, STOCK_PROXY_CHECK_TIMEOUT_MS);\n"
                "            ConnectionsManager.getInstance(currentAccount).checkProxy(proxyInfo.settings, time -> AndroidUtilities.runOnUIThread(() -> {\n"
                "                colgramPendingCheckTimeouts.remove(timeout);\n"
                "                if (!completed.compareAndSet(false, true)) {\n"
                "                    return;\n"
                "                }\n"
                "                AndroidUtilities.cancelRunOnUIThread(timeout);\n"
                "                colgramFinishOrRetryProxyCheck(proxyInfo, time);\n"
                "            }));"
            ),
            "ProxyListActivity track stock proxy check timeout runnables for destroy cleanup (CG41)",
            marker="// COLGRAM_CG41_TRACK_CHECK_TIMEOUTS = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            path,
            [
                (
                    "        final org.colgram.core.ColgramLocalTcpFront front;\n"
                    "        try {\n"
                    "            front = new org.colgram.core.ColgramLocalTcpFront(\n"
                    "                    proxyInfo.settings.getAddress(), proxyInfo.settings.getPort(), true);\n"
                    "        } catch (Throwable unavailable) {\n"
                    "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                    "            finishProxyCheck(proxyInfo, -1);\n"
                    "            return;\n"
                    "        }\n"
                    "        Object built = org.colgram.core.ColgramProxyManager.buildLocalFrontProxySettings(proxyInfo, front.port());\n"
                    "        if (!(built instanceof ProxySettings)) {\n"
                    "            front.close();\n"
                    "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                    "            finishProxyCheck(proxyInfo, -1);\n"
                    "            return;\n"
                    "        }\n"
                    "        final AtomicBoolean bypassDone = new AtomicBoolean(false);\n"
                    "        final Runnable bypassTimeout = () -> {\n"
                    "            if (!bypassDone.compareAndSet(false, true)) {\n"
                    "                return;\n"
                    "            }\n"
                    "            front.close();\n"
                    "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                    "            finishProxyCheck(proxyInfo, -1);\n"
                    "        };\n"
                    "        AndroidUtilities.runOnUIThread(bypassTimeout, STOCK_PROXY_CHECK_TIMEOUT_MS);\n"
                    "        ConnectionsManager.getInstance(currentAccount).checkProxy((ProxySettings) built, bypassTime -> AndroidUtilities.runOnUIThread(() -> {\n"
                    "            if (!bypassDone.compareAndSet(false, true)) {\n"
                    "                return;\n"
                    "            }\n"
                    "            AndroidUtilities.cancelRunOnUIThread(bypassTimeout);\n"
                    "            front.close();\n"
                    "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, bypassTime >= 0);\n"
                    "            finishProxyCheck(proxyInfo, bypassTime);\n"
                    "        }));"
                ),
            ],
            (
                "        // COLGRAM_CG41_TRACK_PROBE_FRONTS = 1\n"
                "        final org.colgram.core.ColgramLocalTcpFront front;\n"
                "        try {\n"
                "            front = new org.colgram.core.ColgramLocalTcpFront(\n"
                "                    proxyInfo.settings.getAddress(), proxyInfo.settings.getPort(), true);\n"
                "        } catch (Throwable unavailable) {\n"
                "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                "            finishProxyCheck(proxyInfo, -1);\n"
                "            return;\n"
                "        }\n"
                "        colgramActiveProbeFronts.add(front);\n"
                "        Object built = org.colgram.core.ColgramProxyManager.buildLocalFrontProxySettings(proxyInfo, front.port());\n"
                "        if (!(built instanceof ProxySettings)) {\n"
                "            colgramActiveProbeFronts.remove(front);\n"
                "            front.close();\n"
                "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                "            finishProxyCheck(proxyInfo, -1);\n"
                "            return;\n"
                "        }\n"
                "        final AtomicBoolean bypassDone = new AtomicBoolean(false);\n"
                "        final Runnable[] bypassTimeoutRef = new Runnable[1];\n"
                "        final Runnable bypassTimeout = () -> {\n"
                "            colgramPendingCheckTimeouts.remove(bypassTimeoutRef[0]);\n"
                "            if (!bypassDone.compareAndSet(false, true)) {\n"
                "                return;\n"
                "            }\n"
                "            colgramActiveProbeFronts.remove(front);\n"
                "            front.close();\n"
                "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                "            finishProxyCheck(proxyInfo, -1);\n"
                "        };\n"
                "        bypassTimeoutRef[0] = bypassTimeout;\n"
                "        colgramPendingCheckTimeouts.add(bypassTimeout);\n"
                "        AndroidUtilities.runOnUIThread(bypassTimeout, STOCK_PROXY_CHECK_TIMEOUT_MS);\n"
                "        ConnectionsManager.getInstance(currentAccount).checkProxy((ProxySettings) built, bypassTime -> AndroidUtilities.runOnUIThread(() -> {\n"
                "            colgramPendingCheckTimeouts.remove(bypassTimeout);\n"
                "            if (!bypassDone.compareAndSet(false, true)) {\n"
                "                return;\n"
                "            }\n"
                "            AndroidUtilities.cancelRunOnUIThread(bypassTimeout);\n"
                "            colgramActiveProbeFronts.remove(front);\n"
                "            front.close();\n"
                "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, bypassTime >= 0);\n"
                "            finishProxyCheck(proxyInfo, bypassTime);\n"
                "        }));"
            ),
            "ProxyListActivity track ColgramLocalTcpFront & bypass check timeouts for destroy cleanup (CG41)",
            marker="// COLGRAM_CG41_TRACK_PROBE_FRONTS = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # 14. CG54: WARP UI races, NPE/ClassCastException guards, off-main teardown/probe alloc, non-blocking DPI poll, copy polish
    changed |= _patch_variants(
        path,
        [
            (
                "    private final java.util.Set<Runnable> colgramPendingCheckTimeouts =\n"
                "            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());\n"
            ),
        ],
        (
            "    private final java.util.Set<Runnable> colgramPendingCheckTimeouts =\n"
            "            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());\n"
            "    // colgram-cg54-sysdpi-poll-field\n"
            "    private Runnable colgramSystemDpiPollRunnable;\n"
        ),
        "ProxyListActivity add colgramSystemDpiPollRunnable field (CG54)",
        marker="// colgram-cg54-sysdpi-poll-field",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_variants(
        path,
        [
            (
                "        colgramRouteHandler.removeCallbacks(colgramRouteRefresh);\n"
                "        // COLGRAM_CG41_DESTROY_PROBE_CLEANUP = 1\n"
            ),
        ],
        (
            "        colgramRouteHandler.removeCallbacks(colgramRouteRefresh);\n"
            "        // colgram-cg54-sysdpi-poll-destroy\n"
            "        if (colgramSystemDpiPollRunnable != null) {\n"
            "            colgramRouteHandler.removeCallbacks(colgramSystemDpiPollRunnable);\n"
            "            colgramSystemDpiPollRunnable = null;\n"
            "        }\n"
            "        // COLGRAM_CG41_DESTROY_PROBE_CLEANUP = 1\n"
        ),
        "ProxyListActivity cancel colgramSystemDpiPollRunnable on destroy (CG54)",
        marker="// colgram-cg54-sysdpi-poll-destroy",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_variants(
        path,
        [
            (
                "        colgramSubscription.stopForAlternativeRoute(context);\n"
                "        org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(context);\n"
                "        org.colgram.core.ColgramProxyManager.cancelProxySelection();\n"
                "        if (org.colgram.core.ColgramWarpTunnel.isUp() || org.colgram.core.ColgramWarpTunnel.isReconnecting()) {\n"
                "            org.colgram.core.ColgramWarpTunnel.cancelPendingStart();\n"
                "        }\n"
                "        final long token = warpOperationsGate.begin();\n"
                "        warpRouteEpoch = org.colgram.core.ColgramRouteEpoch.next();\n"
                "        waitingWarpConsent = token;\n"
                "        warpStartPending = true;\n"
                "        warpUiFailure = null;\n"
                "        org.colgram.core.ColgramConfig.setWarpEnabled(true);\n"
                "        org.colgram.core.ColgramWarpTunnel.clearFailure();\n"
                "        refreshWarpState();\n"
                "        warpOperations.execute(() -> {\n"
                "            if (!warpRequested(token)) {\n"
                "                warpOperationsGate.finish(token);\n"
                "                return;\n"
                "            }\n"
                "            try {\n"
                "                // MASQUE obtains its own identity in the isolated service. Only WireGuard needs this registration."
            ),
        ],
        (
            "        colgramSubscription.abandonConsent();\n"
            "        org.colgram.core.ColgramProxyManager.cancelProxySelection();\n"
            "        if (org.colgram.core.ColgramWarpTunnel.isUp() || org.colgram.core.ColgramWarpTunnel.isReconnecting()) {\n"
            "            org.colgram.core.ColgramWarpTunnel.cancelPendingStart();\n"
            "        }\n"
            "        final long token = warpOperationsGate.begin();\n"
            "        warpRouteEpoch = org.colgram.core.ColgramRouteEpoch.next();\n"
            "        waitingWarpConsent = token;\n"
            "        warpStartPending = true;\n"
            "        warpUiFailure = null;\n"
            "        org.colgram.core.ColgramConfig.setWarpEnabled(true);\n"
            "        org.colgram.core.ColgramWarpTunnel.clearFailure();\n"
            "        refreshWarpState();\n"
            "        warpOperations.execute(() -> {\n"
            "            if (!warpRequested(token)) {\n"
            "                warpOperationsGate.finish(token);\n"
            "                return;\n"
            "            }\n"
            "            try {\n"
            "                // colgram-cg54-warp-start-bg-teardown\n"
            "                colgramSubscription.stopForAlternativeRoute(context);\n"
            "                org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(context);\n"
            "                if (!warpRequested(token)) {\n"
            "                    warpOperationsGate.finish(token);\n"
            "                    return;\n"
            "                }\n"
            "                // MASQUE obtains its own identity in the isolated service. Only WireGuard needs this registration."
        ),
        "ProxyListActivity move stopForAlternativeRoute and stopSystemDpi off UI thread in startWarpFromProxyScreen (CG54)",
        marker="// colgram-cg54-warp-start-bg-teardown",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_variants(
        path,
        [
            (
                "    private void cancelWarpFromProxyScreen() {\n"
                "        org.colgram.core.ColgramRouteEpoch.next();\n"
                "        warpOperationsGate.cancel();\n"
                "        waitingWarpConsent = -1L;\n"
                "        warpStartPending = false;\n"
                "        warpUiFailure = null;\n"
                "        org.colgram.core.ColgramConfig.setWarpEnabled(false);\n"
                "        org.colgram.core.ColgramWarpTunnel.cancelPendingStart();\n"
                "        final android.content.Context source = getContext();\n"
                "        if (source != null) {\n"
                "            final android.content.Context context = source.getApplicationContext();\n"
                "            Thread stopThread = new Thread(() -> {\n"
                "                if (!org.colgram.core.ColgramConfig.isWarpEnabled()) {\n"
                "                    org.colgram.core.ColgramWarpTunnel.stop(context);\n"
                "                    org.colgram.core.ColgramProxyManager.ensureLocalBaseRoute(context);\n"
                "                }\n"
                "                refreshWarpState();\n"
                "            }, \"colgram-warp-cancel\");\n"
                "            stopThread.setDaemon(true);\n"
                "            stopThread.start();\n"
                "        }\n"
                "        refreshWarpState();\n"
                "    }"
            ),
        ],
        (
            "    private void cancelWarpFromProxyScreen() {\n"
            "        final long stopEpoch = org.colgram.core.ColgramRouteEpoch.next();\n"
            "        warpOperationsGate.cancel();\n"
            "        waitingWarpConsent = -1L;\n"
            "        warpStartPending = false;\n"
            "        warpUiFailure = null;\n"
            "        org.colgram.core.ColgramConfig.setWarpEnabled(false);\n"
            "        org.colgram.core.ColgramWarpTunnel.cancelPendingStart();\n"
            "        final android.content.Context source = getContext();\n"
            "        if (source != null) {\n"
            "            final android.content.Context context = source.getApplicationContext();\n"
            "            Thread stopThread = new Thread(() -> {\n"
            "                // colgram-cg54-cancel-epoch-guard\n"
            "                if (org.colgram.core.ColgramRouteEpoch.isCurrent(stopEpoch)\n"
            "                        && !org.colgram.core.ColgramConfig.isWarpEnabled()) {\n"
            "                    org.colgram.core.ColgramWarpTunnel.stop(context);\n"
            "                    if (org.colgram.core.ColgramRouteEpoch.isCurrent(stopEpoch)) {\n"
            "                        org.colgram.core.ColgramProxyManager.ensureLocalBaseRoute(context);\n"
            "                    }\n"
            "                }\n"
            "                refreshWarpState();\n"
            "            }, \"colgram-warp-cancel\");\n"
            "            stopThread.setDaemon(true);\n"
            "            stopThread.start();\n"
            "        }\n"
            "        refreshWarpState();\n"
            "    }"
        ),
        "ProxyListActivity guard cancelWarpFromProxyScreen stopThread with ColgramRouteEpoch.isCurrent (CG54)",
        marker="// colgram-cg54-cancel-epoch-guard",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_variants(
        path,
        [
            (
                "                // COLGRAM_CG40_WARP_DIRECT_TUN = 1\n"
                "                org.colgram.core.ColgramProxyManager.disableProxy(context);"
            ),
        ],
        (
            "                // COLGRAM_CG40_WARP_DIRECT_TUN = 1\n"
            "                // colgram-cg54-disable-proxy-sync\n"
            "                org.colgram.core.ColgramProxyManager.disableProxySync(context);"
        ),
        "ProxyListActivity use synchronous disableProxySync in bringWarpUp (CG54)",
        marker="// colgram-cg54-disable-proxy-sync",
        eol_patch_fn=eol_patch_fn,
    )
    norm_now, _ = _read_norm(path)
    if "private void toggleSystemDpiFromProxyScreen()" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "        if (\"running\".equals(st) || \"starting\".equals(st) || \"stopping\".equals(st)\n"
                    "                || colgramSystemDpiPending\n"
                    "                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(app)) {\n"
                    "            colgramSystemDpiPending = false;\n"
                    "            org.colgram.core.ColgramRouteEpoch.next();\n"
                    "            warpOperations.execute(() -> {\n"
                    "                org.colgram.core.ColgramCallSocksTunnel.forceStopSystemDpi(app);\n"
                    "                org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 2500L);\n"
                    "                refreshWarpState();\n"
                    "            });\n"
                    "            refreshWarpState();\n"
                    "            return;\n"
                    "        }"
                ),
            ],
            (
                "        if (\"running\".equals(st) || \"starting\".equals(st) || \"stopping\".equals(st)\n"
                "                || colgramSystemDpiPending\n"
                "                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(app)) {\n"
                "            colgramSystemDpiPending = false;\n"
                "            // colgram-cg54-sysdpi-poll-cancel-toggle\n"
                "            if (colgramSystemDpiPollRunnable != null) {\n"
                "                colgramRouteHandler.removeCallbacks(colgramSystemDpiPollRunnable);\n"
                "                colgramSystemDpiPollRunnable = null;\n"
                "            }\n"
                "            org.colgram.core.ColgramRouteEpoch.next();\n"
                "            warpOperations.execute(() -> {\n"
                "                org.colgram.core.ColgramCallSocksTunnel.forceStopSystemDpi(app);\n"
                "                org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 2500L);\n"
                "                refreshWarpState();\n"
                "            });\n"
                "            refreshWarpState();\n"
                "            return;\n"
                "        }"
            ),
            "ProxyListActivity cancel systemDpi poll when toggling off (CG54)",
            marker="// colgram-cg54-sysdpi-poll-cancel-toggle",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if "private void startSystemDpiNow(Context app)" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "    private void startSystemDpiNow(Context app) {\n"
                    "        colgramSystemDpiPending = true;\n"
                    "        org.colgram.core.ColgramRouteEpoch.next();\n"
                    "        refreshWarpState();\n"
                    "        warpOperations.execute(() -> {\n"
                    "            String err = null;\n"
                    "            try {\n"
                    "                if (!org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 3000L)) {\n"
                    "                    err = \"VPN_TEARDOWN_TIMEOUT\";\n"
                    "                } else {\n"
                    "                    org.colgram.core.ColgramCallSocksTunnel.startSystemDpi(app);\n"
                    "                    for (int i = 0; i < 40; i++) {\n"
                    "                        String curSt = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);\n"
                    "                        if (!\"starting\".equals(curSt)) {\n"
                    "                            if (\"failed\".equals(curSt) || !\"running\".equals(curSt)) {\n"
                    "                                String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);\n"
                    "                                err = (last != null && !last.isEmpty()) ? last : (\"VPN_\" + curSt);\n"
                    "                            }\n"
                    "                            break;\n"
                    "                        }\n"
                    "                        try { Thread.sleep(75L); } catch (InterruptedException ie) {\n"
                    "                            Thread.currentThread().interrupt();\n"
                    "                            break;\n"
                    "                        }\n"
                    "                    }\n"
                    "                    if (err == null && \"starting\".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app))) {\n"
                    "                        String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);\n"
                    "                        if (last != null && !last.isEmpty()) {\n"
                    "                            err = last;\n"
                    "                        }\n"
                    "                    }\n"
                    "                }\n"
                    "            } catch (Throwable t) {\n"
                    "                String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);\n"
                    "                err = (last != null && !last.isEmpty()) ? last : t.getClass().getSimpleName();\n"
                    "            }\n"
                    "            final String finalErr = err;\n"
                    "            AndroidUtilities.runOnUIThread(() -> {\n"
                    "                colgramSystemDpiPending = false;\n"
                    "                if (finalErr != null && getContext() != null) {\n"
                    "                    ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info, \"Локальный обход: \" + finalErr, true);\n"
                    "                }\n"
                    "                refreshWarpState();\n"
                    "            });\n"
                    "        });\n"
                    "    }"
                ),
            ],
            (
                "    private void startSystemDpiNow(Context app) {\n"
                "        // colgram-cg54-sysdpi-nonblocking-poll\n"
                "        colgramSystemDpiPending = true;\n"
                "        final long startEpoch = org.colgram.core.ColgramRouteEpoch.next();\n"
                "        if (colgramSystemDpiPollRunnable != null) {\n"
                "            colgramRouteHandler.removeCallbacks(colgramSystemDpiPollRunnable);\n"
                "            colgramSystemDpiPollRunnable = null;\n"
                "        }\n"
                "        refreshWarpState();\n"
                "        warpOperations.execute(() -> {\n"
                "            if (!org.colgram.core.ColgramRouteEpoch.isCurrent(startEpoch)) return;\n"
                "            String err = null;\n"
                "            try {\n"
                "                if (!org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 3000L)) {\n"
                "                    err = \"VPN_TEARDOWN_TIMEOUT\";\n"
                "                } else if (org.colgram.core.ColgramRouteEpoch.isCurrent(startEpoch)) {\n"
                "                    org.colgram.core.ColgramCallSocksTunnel.startSystemDpi(app);\n"
                "                }\n"
                "            } catch (Throwable t) {\n"
                "                String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);\n"
                "                err = (last != null && !last.isEmpty()) ? last : t.getClass().getSimpleName();\n"
                "            }\n"
                "            final String finalErr = err;\n"
                "            AndroidUtilities.runOnUIThread(() -> {\n"
                "                if (!org.colgram.core.ColgramRouteEpoch.isCurrent(startEpoch)) return;\n"
                "                if (finalErr != null) {\n"
                "                    colgramSystemDpiPending = false;\n"
                "                    if (getContext() != null) {\n"
                "                        ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info, \"Локальный обход: \" + finalErr, true);\n"
                "                    }\n"
                "                    refreshWarpState();\n"
                "                    return;\n"
                "                }\n"
                "                final int[] attempts = new int[1];\n"
                "                colgramSystemDpiPollRunnable = new Runnable() {\n"
                "                    @Override public void run() {\n"
                "                        if (!org.colgram.core.ColgramRouteEpoch.isCurrent(startEpoch)) {\n"
                "                            colgramSystemDpiPollRunnable = null;\n"
                "                            return;\n"
                "                        }\n"
                "                        String curSt = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);\n"
                "                        if (!\"starting\".equals(curSt)) {\n"
                "                            colgramSystemDpiPollRunnable = null;\n"
                "                            colgramSystemDpiPending = false;\n"
                "                            if (\"failed\".equals(curSt) || !\"running\".equals(curSt)) {\n"
                "                                String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);\n"
                "                                String pollErr = (last != null && !last.isEmpty()) ? last : (\"VPN_\" + curSt);\n"
                "                                if (getContext() != null) {\n"
                "                                    ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info, \"Локальный обход: \" + pollErr, true);\n"
                "                                }\n"
                "                            }\n"
                "                            refreshWarpState();\n"
                "                            return;\n"
                "                        }\n"
                "                        if (++attempts[0] >= 40) {\n"
                "                            colgramSystemDpiPollRunnable = null;\n"
                "                            colgramSystemDpiPending = false;\n"
                "                            String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);\n"
                "                            if (last != null && !last.isEmpty() && getContext() != null) {\n"
                "                                ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info, \"Локальный обход: \" + last, true);\n"
                "                            }\n"
                "                            refreshWarpState();\n"
                "                            return;\n"
                "                        }\n"
                "                        colgramRouteHandler.postDelayed(this, 75L);\n"
                "                    }\n"
                "                };\n"
                "                colgramRouteHandler.postDelayed(colgramSystemDpiPollRunnable, 75L);\n"
                "            });\n"
                "        });\n"
                "    }"
            ),
            "ProxyListActivity poll systemDpiStatus via handler postDelayed instead of blocking OPERATIONS (CG54)",
            marker="// colgram-cg54-sysdpi-nonblocking-poll",
            eol_patch_fn=eol_patch_fn,
        )
        # CG64.4: Widen colgramSystemDpiPollRunnable 75ms (40 tries) -> 300ms (10 tries, same 3s cap)
        changed |= _patch_variants(
            path,
            [
                (
                    "                        if (++attempts[0] >= 40) {\n"
                    "                            colgramSystemDpiPollRunnable = null;\n"
                    "                            colgramSystemDpiPending = false;\n"
                    "                            String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);\n"
                    "                            if (last != null && !last.isEmpty() && getContext() != null) {\n"
                    "                                ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info, \"Локальный обход: \" + last, true);\n"
                    "                            }\n"
                    "                            refreshWarpState();\n"
                    "                            return;\n"
                    "                        }\n"
                    "                        colgramRouteHandler.postDelayed(this, 75L);\n"
                    "                    }\n"
                    "                };\n"
                    "                colgramRouteHandler.postDelayed(colgramSystemDpiPollRunnable, 75L);"
                ),
            ],
            (
                "                        // colgram-cg644-sysdpi-poll-300ms\n"
                "                        if (++attempts[0] >= 10) {\n"
                "                            colgramSystemDpiPollRunnable = null;\n"
                "                            colgramSystemDpiPending = false;\n"
                "                            String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);\n"
                "                            if (last != null && !last.isEmpty() && getContext() != null) {\n"
                "                                ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info, \"Локальный обход: \" + last, true);\n"
                "                            }\n"
                "                            refreshWarpState();\n"
                "                            return;\n"
                "                        }\n"
                "                        colgramRouteHandler.postDelayed(this, 300L);\n"
                "                    }\n"
                "                };\n"
                "                colgramRouteHandler.postDelayed(colgramSystemDpiPollRunnable, 300L);"
            ),
            "ProxyListActivity widen colgramSystemDpiPollRunnable 75ms->300ms (10 tries, 3s cap) (CG64.4)",
            marker="// colgram-cg644-sysdpi-poll-300ms",
            eol_patch_fn=eol_patch_fn,
        )
    # CG64.4: widen colgramRouteRefresh fallback poll 1s/2s -> 2s/5s.
    changed |= _patch_variants(
        path,
        [
            (
                "            boolean colgramIdleRoute = !proxyPending && !colgramSystemDpiPending && !warpStartPending;\n"
                "            colgramRouteHandler.postDelayed(this, colgramIdleRoute ? 2000L : 1000L);"
            ),
            (
                "            colgramLastProxyPending = proxyPending;\n"
                "            colgramLastWarpDesired = warpDesired;\n"
                "            colgramRouteHandler.postDelayed(this, 1000L);"
            ),
        ],
        (
            "            // colgram-cg644-route-poll-5s\n"
            "            boolean colgramIdleRoute = !proxyPending && !colgramSystemDpiPending && !warpStartPending;\n"
            "            colgramRouteHandler.postDelayed(this, colgramIdleRoute ? 5000L : 2000L);"
        ),
        "ProxyListActivity widen colgramRouteRefresh fallback poll 1s/2s->2s/5s (CG64.4)",
        marker="// colgram-cg644-route-poll-5s",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_variants(
        path,
        [
            (
                "        if (id == NotificationCenter.proxyChangedByRotation) {\n"
                "            // colgram-cg54-proxy-notif-guards\n"
                "            if (listView != null) {\n"
                "                listView.forAllChild(view -> {\n"
                "                    RecyclerView.ViewHolder holder = listView.getChildViewHolder(view);\n"
                "                    if (holder.itemView instanceof TextDetailProxyCell) {\n"
                "                        TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;\n"
                "                        cell.setChecked(cell.currentInfo == SharedConfig.currentProxy);\n"
                "                        cell.updateStatus();\n"
                "                    }\n"
                "                });\n"
                "            }\n"
                "\n"
                "            updateRows(false);"
            ),
            (
                "        if (id == NotificationCenter.proxyChangedByRotation) {\n"
                "            listView.forAllChild(view -> {\n"
                "                RecyclerView.ViewHolder holder = listView.getChildViewHolder(view);\n"
                "                if (holder.itemView instanceof TextDetailProxyCell) {\n"
                "                    TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;\n"
                "                    cell.setChecked(cell.currentInfo == SharedConfig.currentProxy);\n"
                "                    cell.updateStatus();\n"
                "                }\n"
                "            });\n"
                "\n"
                "            updateRows(false);"
            ),
        ],
        (
            "        if (id == NotificationCenter.proxyChangedByRotation) {\n"
            "            // colgram-cg54-proxy-notif-guards\n"
            "            // colgram-cg57-proxy-holder-null\n"
            "            if (listView != null) {\n"
            "                listView.forAllChild(view -> {\n"
            "                    RecyclerView.ViewHolder holder = listView.getChildViewHolder(view);\n"
            "                    if (holder != null && holder.itemView instanceof TextDetailProxyCell) {\n"
            "                        TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;\n"
            "                        cell.setChecked(cell.currentInfo == SharedConfig.currentProxy);\n"
            "                        cell.updateStatus();\n"
            "                    }\n"
            "                });\n"
            "            }\n"
            "\n"
            "            updateRows(false);"
        ),
        "ProxyListActivity guard listView != null and holder != null on proxyChangedByRotation (CG54+CG57)",
        marker="// colgram-cg57-proxy-holder-null",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_variants(
        path,
        [
            (
                "                        if (holder != null) {\n"
                "                            TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;\n"
                "                            cell.updateStatus();\n"
                "                        }"
            ),
        ],
        (
            "                        // colgram-cg54-proxycell-instanceof-1\n"
            "                        if (holder != null && holder.itemView instanceof TextDetailProxyCell) {\n"
            "                            TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;\n"
            "                            cell.updateStatus();\n"
            "                        }"
        ),
        "ProxyListActivity guard TextDetailProxyCell instanceof on didUpdateConnectionState (CG54)",
        marker="// colgram-cg54-proxycell-instanceof-1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_variants(
        path,
        [
            (
                "                    if (holder != null) {\n"
                "                        TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;\n"
                "                        cell.updateStatus();\n"
                "                    }"
            ),
        ],
        (
            "                    // colgram-cg54-proxycell-instanceof-2\n"
            "                    if (holder != null && holder.itemView instanceof TextDetailProxyCell) {\n"
            "                        TextDetailProxyCell cell = (TextDetailProxyCell) holder.itemView;\n"
            "                        cell.updateStatus();\n"
            "                    }"
        ),
        "ProxyListActivity guard TextDetailProxyCell instanceof on proxyCheckDone (CG54)",
        marker="// colgram-cg54-proxycell-instanceof-2",
        eol_patch_fn=eol_patch_fn,
    )
    norm_now, _ = _read_norm(path)
    if "// COLGRAM_CG41_TRACK_PROBE_FRONTS = 1" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "        // COLGRAM_CG41_TRACK_PROBE_FRONTS = 1\n"
                    "        final org.colgram.core.ColgramLocalTcpFront front;\n"
                    "        try {\n"
                    "            front = new org.colgram.core.ColgramLocalTcpFront(\n"
                    "                    proxyInfo.settings.getAddress(), proxyInfo.settings.getPort(), true);\n"
                    "        } catch (Throwable unavailable) {\n"
                    "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                    "            finishProxyCheck(proxyInfo, -1);\n"
                    "            return;\n"
                    "        }\n"
                    "        colgramActiveProbeFronts.add(front);\n"
                    "        Object built = org.colgram.core.ColgramProxyManager.buildLocalFrontProxySettings(proxyInfo, front.port());\n"
                    "        if (!(built instanceof ProxySettings)) {\n"
                    "            colgramActiveProbeFronts.remove(front);\n"
                    "            front.close();\n"
                    "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                    "            finishProxyCheck(proxyInfo, -1);\n"
                    "            return;\n"
                    "        }\n"
                    "        final AtomicBoolean bypassDone = new AtomicBoolean(false);\n"
                    "        final Runnable[] bypassTimeoutRef = new Runnable[1];\n"
                    "        final Runnable bypassTimeout = () -> {\n"
                    "            colgramPendingCheckTimeouts.remove(bypassTimeoutRef[0]);\n"
                    "            if (!bypassDone.compareAndSet(false, true)) {\n"
                    "                return;\n"
                    "            }\n"
                    "            colgramActiveProbeFronts.remove(front);\n"
                    "            front.close();\n"
                    "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                    "            finishProxyCheck(proxyInfo, -1);\n"
                    "        };\n"
                    "        bypassTimeoutRef[0] = bypassTimeout;\n"
                    "        colgramPendingCheckTimeouts.add(bypassTimeout);\n"
                    "        AndroidUtilities.runOnUIThread(bypassTimeout, STOCK_PROXY_CHECK_TIMEOUT_MS);\n"
                    "        ConnectionsManager.getInstance(currentAccount).checkProxy((ProxySettings) built, bypassTime -> AndroidUtilities.runOnUIThread(() -> {\n"
                    "            colgramPendingCheckTimeouts.remove(bypassTimeout);\n"
                    "            if (!bypassDone.compareAndSet(false, true)) {\n"
                    "                return;\n"
                    "            }\n"
                    "            AndroidUtilities.cancelRunOnUIThread(bypassTimeout);\n"
                    "            colgramActiveProbeFronts.remove(front);\n"
                    "            front.close();\n"
                    "            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, bypassTime >= 0);\n"
                    "            finishProxyCheck(proxyInfo, bypassTime);\n"
                    "        }));"
                ),
            ],
            (
                "        // COLGRAM_CG41_TRACK_PROBE_FRONTS = 1\n"
                "        // colgram-cg54-probe-front-off-ui\n"
                "        final String targetHost = proxyInfo.settings.getAddress();\n"
                "        final int targetPort = proxyInfo.settings.getPort();\n"
                "        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {\n"
                "            org.colgram.core.ColgramLocalTcpFront opened = null;\n"
                "            try {\n"
                "                opened = new org.colgram.core.ColgramLocalTcpFront(targetHost, targetPort, true);\n"
                "            } catch (Throwable ignored) {}\n"
                "            final org.colgram.core.ColgramLocalTcpFront front = opened;\n"
                "            AndroidUtilities.runOnUIThread(() -> {\n"
                "                if (isFinishing()) {\n"
                "                    if (front != null) {\n"
                "                        try { front.close(); } catch (Throwable ignored) {}\n"
                "                    }\n"
                "                    return;\n"
                "                }\n"
                "                if (front == null) {\n"
                "                    org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                "                    finishProxyCheck(proxyInfo, -1);\n"
                "                    return;\n"
                "                }\n"
                "                colgramActiveProbeFronts.add(front);\n"
                "                Object built = org.colgram.core.ColgramProxyManager.buildLocalFrontProxySettings(proxyInfo, front.port());\n"
                "                if (!(built instanceof ProxySettings)) {\n"
                "                    colgramActiveProbeFronts.remove(front);\n"
                "                    front.close();\n"
                "                    org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                "                    finishProxyCheck(proxyInfo, -1);\n"
                "                    return;\n"
                "                }\n"
                "                final AtomicBoolean bypassDone = new AtomicBoolean(false);\n"
                "                final Runnable[] bypassTimeoutRef = new Runnable[1];\n"
                "                final Runnable bypassTimeout = () -> {\n"
                "                    colgramPendingCheckTimeouts.remove(bypassTimeoutRef[0]);\n"
                "                    if (!bypassDone.compareAndSet(false, true)) {\n"
                "                        return;\n"
                "                    }\n"
                "                    colgramActiveProbeFronts.remove(front);\n"
                "                    front.close();\n"
                "                    org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);\n"
                "                    finishProxyCheck(proxyInfo, -1);\n"
                "                };\n"
                "                bypassTimeoutRef[0] = bypassTimeout;\n"
                "                colgramPendingCheckTimeouts.add(bypassTimeout);\n"
                "                AndroidUtilities.runOnUIThread(bypassTimeout, STOCK_PROXY_CHECK_TIMEOUT_MS);\n"
                "                ConnectionsManager.getInstance(currentAccount).checkProxy((ProxySettings) built, bypassTime -> AndroidUtilities.runOnUIThread(() -> {\n"
                "                    colgramPendingCheckTimeouts.remove(bypassTimeout);\n"
                "                    if (!bypassDone.compareAndSet(false, true)) {\n"
                "                        return;\n"
                "                    }\n"
                "                    AndroidUtilities.cancelRunOnUIThread(bypassTimeout);\n"
                "                    colgramActiveProbeFronts.remove(front);\n"
                "                    front.close();\n"
                "                    org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, bypassTime >= 0);\n"
                "                    finishProxyCheck(proxyInfo, bypassTime);\n"
                "                }));\n"
                "            });\n"
                "        });"
            ),
            "ProxyListActivity allocate ColgramLocalTcpFront off UI thread (CG54)",
            marker="// colgram-cg54-probe-front-off-ui",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            path,
            [
                (
                    "        // colgram-cg54-probe-front-off-ui\n"
                    "        final String targetHost = proxyInfo.settings.getAddress();\n"
                    "        final int targetPort = proxyInfo.settings.getPort();\n"
                    "        Utilities.globalQueue.postRunnable(() -> {\n"
                ),
            ],
            (
                "        // colgram-cg54-probe-front-off-ui\n"
                "        final String targetHost = proxyInfo.settings.getAddress();\n"
                "        final int targetPort = proxyInfo.settings.getPort();\n"
                "        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {\n"
            ),
            "ProxyListActivity qualify org.telegram.messenger.Utilities in probe-front-off-ui (CG54 hotfix)",
            marker="org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {\n            org.colgram.core.ColgramLocalTcpFront opened = null;",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if "// colgram-cg51-netpulse-v2-hero" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "                    } else if (org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()) {\n"
                    "                        // colgram-cg51-netpulse-v2-hero\n"
                    "                        boolean v2Up = org.colgram.core.ColgramDpiBypass.isL3RelayCascadeActive();\n"
                    "                        accent = v2Up ? ColgramMenuChrome.COLOR_EMERALD : ColgramMenuChrome.COLOR_AMBER;\n"
                    "                        badgeIcon = v2Up ? R.drawable.outline_shield_check : R.drawable.outline_shield_plain_24;\n"
                    "                        subtitle = org.colgram.core.ColgramDpiBypass.unifiedUserStatus();\n"
                    "                    } else if (l3CascadeActive) {\n"
                    "                        accent = ColgramMenuChrome.COLOR_EMERALD;\n"
                    "                        badgeIcon = R.drawable.outline_shield_check;\n"
                    "                        subtitle = \"Резервный канал обхода активен\";\n"
                    "                    } else if (l3Exhausted) {\n"
                    "                        accent = ColgramMenuChrome.COLOR_CRIMSON;\n"
                    "                        badgeIcon = R.drawable.outline_shield_plain_24;\n"
                    "                        subtitle = \"Оператор блокирует прямое подключение · включите WARP или VPN\";"
                ),
            ],
            (
                "                    } else if (l3Exhausted) {\n"
                "                        // colgram-cg54-hero-l3-priority\n"
                "                        accent = ColgramMenuChrome.COLOR_CRIMSON;\n"
                "                        badgeIcon = R.drawable.outline_shield_plain_24;\n"
                "                        subtitle = \"Оператор блокирует прямое подключение · включите WARP или VPN\";\n"
                "                    } else if (org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()) {\n"
                "                        // colgram-cg51-netpulse-v2-hero\n"
                "                        // colgram-cg58-v2-hero-state\n"
                "                        org.colgram.core.net.MasqueH2Engine.State v2State =\n"
                "                                org.colgram.core.net.MasqueH2Engine.getState();\n"
                "                        boolean v2Up = org.colgram.core.net.MasqueH2Engine.isConnected();\n"
                "                        if (v2Up) {\n"
                "                            accent = ColgramMenuChrome.COLOR_EMERALD;\n"
                "                            badgeIcon = R.drawable.outline_shield_check;\n"
                "                            subtitle = \"NetPulse V2 активен · защищённый резервный маршрут\";\n"
                "                        } else if (v2State == org.colgram.core.net.MasqueH2Engine.State.UNREACHABLE) {\n"
                "                            accent = ColgramMenuChrome.COLOR_CRIMSON;\n"
                "                            badgeIcon = R.drawable.outline_shield_plain_24;\n"
                "                            subtitle = \"NetPulse V2 · сервер WARP недоступен\";\n"
                "                        } else if (v2State == org.colgram.core.net.MasqueH2Engine.State.OFFLINE) {\n"
                "                            accent = ColgramMenuChrome.COLOR_AMBER;\n"
                "                            badgeIcon = R.drawable.outline_shield_plain_24;\n"
                "                            subtitle = \"NetPulse V2 · нет сети\";\n"
                "                        } else {\n"
                "                            accent = ColgramMenuChrome.COLOR_AMBER;\n"
                "                            badgeIcon = R.drawable.outline_shield_plain_24;\n"
                "                            subtitle = \"NetPulse V2 · подбор защищённого маршрута…\";\n"
                "                        }\n"
                "                    } else if (l3CascadeActive) {\n"
                "                        accent = ColgramMenuChrome.COLOR_EMERALD;\n"
                "                        badgeIcon = R.drawable.outline_shield_check;\n"
                "                        subtitle = \"Резервный канал обхода активен\";"
            ),
            "ProxyListActivity prioritize l3Exhausted over NetPulse V2 and give V2 a real subtitle (CG54)",
            marker="// colgram-cg54-hero-l3-priority",
            eol_patch_fn=eol_patch_fn,
        )
    changed |= _patch_variants(
        path,
        [
            (
                "        if ((org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending) && warpOperationsGate.isPending()) {\n"
                "            String stage = org.colgram.core.ColgramWarpMasqueTunnel.startupStage();\n"
                "            if (stage == null) stage = waitingWarpConsent >= 0 ? \"разрешение VPN\" : \"запуск\";\n"
                "            return stage + \" · нажмите для отмены\";\n"
                "        }\n"
                "        if (org.colgram.core.ColgramWarpTunnel.isConnected()) return org.colgram.core.ColgramProxyManager.isTelegramConnected()\n"
                "                ? \"WARP подключён · Telegram доступен\" : \"WARP подключён · ожидаем связь с Telegram\";\n"
                "        if (org.colgram.core.ColgramWarpTunnel.isUp()) return \"подключается · нажмите для отмены\";\n"
                "        if (org.colgram.core.ColgramWarpTunnel.isFailoverBypassActive()) {\n"
                "            String failover = org.colgram.core.ColgramWarpTunnel.failoverStatus();\n"
                "            if (failover != null && !failover.isEmpty()) return failover;\n"
                "        }\n"
                "        String failure = org.colgram.core.ColgramWarpTunnel.lastFailureReason();\n"
                "        if (failure == null || failure.isEmpty()) failure = warpUiFailure;\n"
                "        return failure == null || failure.isEmpty() ? \"выключен\" : \"ошибка: \" + failure;"
            ),
        ],
        (
            "        // colgram-cg54-warp-status-copy\n"
            "        if ((org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending) && warpOperationsGate.isPending()) {\n"
            "            String stage = org.colgram.core.ColgramWarpMasqueTunnel.startupStage();\n"
            "            if (stage == null) stage = waitingWarpConsent >= 0 ? \"Разрешение VPN\" : \"Запуск\";\n"
            "            return stage + \" · нажмите для отмены\";\n"
            "        }\n"
            "        if (org.colgram.core.ColgramWarpTunnel.isConnected()) return org.colgram.core.ColgramProxyManager.isTelegramConnected()\n"
            "                ? \"WARP подключён · Telegram доступен\" : \"WARP подключён · ожидаем связь с Telegram\";\n"
            "        if (org.colgram.core.ColgramWarpTunnel.isUp()) return \"Подключается · нажмите для отмены\";\n"
            "        if (org.colgram.core.ColgramWarpTunnel.isFailoverBypassActive()) {\n"
            "            String failover = org.colgram.core.ColgramWarpTunnel.failoverStatus();\n"
            "            if (failover != null && !failover.isEmpty()) return failover;\n"
            "        }\n"
            "        String failure = org.colgram.core.ColgramWarpTunnel.lastFailureReason();\n"
            "        if (failure == null || failure.isEmpty()) failure = warpUiFailure;\n"
            "        return failure == null || failure.isEmpty() ? \"Выключен\" : \"Ошибка: \" + failure;"
        ),
        "ProxyListActivity standardize warpStatusForProxyScreen capitalization (CG54)",
        marker="// colgram-cg54-warp-status-copy",
        eol_patch_fn=eol_patch_fn,
    )
    norm_now, _ = _read_norm(path)
    if "private String colgramSystemDpiStatus()" in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "        if (org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(ctx)) {\n"
                    "            return \"Туннель завис в фоне · нажмите для отключения\";\n"
                    "        }\n"
                    "        if (\"failed\".equals(st)) {\n"
                    "            String err = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(ctx);\n"
                    "            return (err != null && !err.isEmpty())\n"
                    "                    ? (\"Ошибка запуска (\" + err + \") · нажмите для повтора\")\n"
                    "                    : \"Не удалось запустить · нажмите для повтора\";\n"
                    "        }\n"
                    "        return \"YouTube, Discord, браузеры и звонки • без внешнего VPN\";"
                ),
            ],
            (
                "        // colgram-cg54-sysdpi-status-unified\n"
                "        if (org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(ctx)) {\n"
                "            return \"Системный VPN-туннель завис в фоне · нажмите для отключения\";\n"
                "        }\n"
                "        if (\"failed\".equals(st)) {\n"
                "            String err = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(ctx);\n"
                "            return (err != null && !err.isEmpty())\n"
                "                    ? (\"Ошибка запуска (\" + err + \") · нажмите для повтора\")\n"
                "                    : \"Не удалось запустить · нажмите для повтора\";\n"
                "        }\n"
                "        return \"YouTube, Discord, браузеры и звонки · без внешнего VPN · для L3-блокировок (например, AnyDesk) доступен WARP\";"
            ),
            "ProxyListActivity unify colgramSystemDpiStatus copy and separator with ColgramSettingsActivity (CG54)",
            marker="// colgram-cg54-sysdpi-status-unified",
            eol_patch_fn=eol_patch_fn,
        )

    # CG58: ProxyListActivity CME fix, 32-bit V2 WG register skip, V2 hero state, 3rd-party VPN status
    changed |= _patch_variants(
        path,
        [
            (
                "        if (notify) {\n"
                "            proxyList.clear();\n"
                "            for (SharedConfig.ProxyInfo item : SharedConfig.proxyList) {\n"
                "                if (org.colgram.core.ColgramProxyManager.isProxyCatalogVisible(item)) proxyList.add(item);\n"
                "            }"
            ),
        ],
        (
            "        if (notify) {\n"
            "            proxyList.clear();\n"
            "            // colgram-cg58-proxylist-snapshot\n"
            "            java.util.ArrayList<SharedConfig.ProxyInfo> snapshot;\n"
            "            synchronized (SharedConfig.proxyList) {\n"
            "                snapshot = new java.util.ArrayList<>(SharedConfig.proxyList);\n"
            "            }\n"
            "            for (SharedConfig.ProxyInfo item : snapshot) {\n"
            "                if (org.colgram.core.ColgramProxyManager.isProxyCatalogVisible(item)) proxyList.add(item);\n"
            "            }"
        ),
        "ProxyListActivity snapshot SharedConfig.proxyList under lock in updateRows (CG58)",
        marker="// colgram-cg58-proxylist-snapshot",
        eol_patch_fn=eol_patch_fn,
    )
    norm_now, _ = _read_norm(path)
    if (
        "!org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()\n                        && !org.colgram.core.ColgramWarp.isRegistered()"
        not in norm_now
    ):
        changed |= _patch_variants(
            path,
            [
                (
                    "                if (!org.colgram.core.ColgramMasqueNative.isAvailableForProbe()\n"
                    "                        && !org.colgram.core.ColgramWarp.isRegistered()) {\n"
                    "                    org.colgram.core.ColgramWarp.register(context);\n"
                    "                }"
                ),
            ],
            (
                "                // colgram-cg58-v2-skip-wg-register\n"
                "                if (!org.colgram.core.ColgramMasqueNative.isAvailableForProbe()\n"
                "                        && !org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()\n"
                "                        && !org.colgram.core.ColgramWarp.isRegistered()) {\n"
                "                    org.colgram.core.ColgramWarp.register(context);\n"
                "                }"
            ),
            "ProxyListActivity skip WireGuard register when NetPulse V2 is enabled (CG58)",
            marker="// colgram-cg58-v2-skip-wg-register",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if "// colgram-cg51-netpulse-v2-hero" in norm_now and "// colgram-cg58-v2-hero-state" not in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "                    } else if (org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()) {\n"
                    "                        // colgram-cg51-netpulse-v2-hero\n"
                    "                        boolean v2Up = org.colgram.core.ColgramDpiBypass.isL3RelayCascadeActive();\n"
                    "                        accent = v2Up ? ColgramMenuChrome.COLOR_EMERALD : ColgramMenuChrome.COLOR_AMBER;\n"
                    "                        badgeIcon = v2Up ? R.drawable.outline_shield_check : R.drawable.outline_shield_plain_24;\n"
                    "                        subtitle = v2Up\n"
                    "                                ? \"NetPulse V2 активен · защищённый резервный маршрут\"\n"
                    "                                : \"NetPulse V2 · подбор защищённого маршрута…\";"
                ),
            ],
            (
                "                    } else if (org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()) {\n"
                "                        // colgram-cg51-netpulse-v2-hero\n"
                "                        // colgram-cg58-v2-hero-state\n"
                "                        org.colgram.core.net.MasqueH2Engine.State v2State =\n"
                "                                org.colgram.core.net.MasqueH2Engine.getState();\n"
                "                        boolean v2Up = org.colgram.core.net.MasqueH2Engine.isConnected();\n"
                "                        if (v2Up) {\n"
                "                            accent = ColgramMenuChrome.COLOR_EMERALD;\n"
                "                            badgeIcon = R.drawable.outline_shield_check;\n"
                "                            subtitle = \"NetPulse V2 активен · защищённый резервный маршрут\";\n"
                "                        } else if (v2State == org.colgram.core.net.MasqueH2Engine.State.UNREACHABLE) {\n"
                "                            accent = ColgramMenuChrome.COLOR_CRIMSON;\n"
                "                            badgeIcon = R.drawable.outline_shield_plain_24;\n"
                "                            subtitle = \"NetPulse V2 · сервер WARP недоступен\";\n"
                "                        } else if (v2State == org.colgram.core.net.MasqueH2Engine.State.OFFLINE) {\n"
                "                            accent = ColgramMenuChrome.COLOR_AMBER;\n"
                "                            badgeIcon = R.drawable.outline_shield_plain_24;\n"
                "                            subtitle = \"NetPulse V2 · нет сети\";\n"
                "                        } else {\n"
                "                            accent = ColgramMenuChrome.COLOR_AMBER;\n"
                "                            badgeIcon = R.drawable.outline_shield_plain_24;\n"
                "                            subtitle = \"NetPulse V2 · подбор защищённого маршрута…\";\n"
                "                        }"
            ),
            "ProxyListActivity drive NetPulse V2 hero from MasqueH2Engine state (CG58)",
            marker="// colgram-cg58-v2-hero-state",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if (
        "hasExternalSystemVpn(subCtx)" not in norm_now
        and "if (!remoteOn && !pending) {" in norm_now
    ):
        changed |= _patch_variants(
            path,
            [
                (
                    "            if (org.colgram.core.ColgramConfig.isWarpEnabled()) {\n"
                    "                return ColgramSubscriptionControls.label(\n"
                    "                        \"Выключен · трафик через Cloudflare WARP\",\n"
                    "                        \"Off · routed via Cloudflare WARP\");\n"
                    "            }"
                ),
            ],
            (
                "            if (org.colgram.core.ColgramConfig.isWarpEnabled()) {\n"
                "                return ColgramSubscriptionControls.label(\n"
                "                        \"Выключен · трафик через Cloudflare WARP\",\n"
                "                        \"Off · routed via Cloudflare WARP\");\n"
                "            }\n"
                "            // colgram-cg58-proxy-sub-external-vpn\n"
                "            android.content.Context subCtx = getContext();\n"
                "            if (subCtx != null && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(subCtx)) {\n"
                "                return ColgramSubscriptionControls.label(\n"
                "                        \"Внешний VPN активен · локальный обход на паузе\",\n"
                "                        \"External VPN active · local bypass paused\");\n"
                "            }"
            ),
            "ProxyListActivity show external VPN status in colgramUseProxySubtitle (CG58)",
            marker="// colgram-cg58-proxy-sub-external-vpn",
            eol_patch_fn=eol_patch_fn,
        )
    elif "hasExternalSystemVpn(subCtx)" not in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "        if (!remoteOn && !pending && org.colgram.core.ColgramConfig.isWarpEnabled()) {\n"
                    "            return ColgramSubscriptionControls.label(\n"
                    "                    \"Выключен · трафик через Cloudflare WARP\",\n"
                    "                    \"Off · routed via Cloudflare WARP\");\n"
                    "        }"
                ),
            ],
            (
                "        if (!remoteOn && !pending && org.colgram.core.ColgramConfig.isWarpEnabled()) {\n"
                "            return ColgramSubscriptionControls.label(\n"
                "                    \"Выключен · трафик через Cloudflare WARP\",\n"
                "                    \"Off · routed via Cloudflare WARP\");\n"
                "        }\n"
                "        // colgram-cg58-proxy-sub-external-vpn\n"
                "        android.content.Context subCtx = getContext();\n"
                "        if (!remoteOn && !pending && subCtx != null\n"
                "                && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(subCtx)) {\n"
                "            return ColgramSubscriptionControls.label(\n"
                "                    \"Внешний VPN активен · локальный обход на паузе\",\n"
                "                    \"External VPN active · local bypass paused\");\n"
                "        }"
            ),
            "ProxyListActivity show external VPN status in colgramUseProxySubtitle (CG58)",
            marker="// colgram-cg58-proxy-sub-external-vpn",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if "hasExternalSystemVpn(dpiCtx)" not in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "    private String colgramDpiStatus() {\n"
                    "        if (!org.colgram.core.ColgramDpiBypass.isBound()) return org.colgram.core.ColgramDpiBypass.upstreamStatus();"
                ),
            ],
            (
                "    private String colgramDpiStatus() {\n"
                "        // colgram-cg58-dpi-external-vpn\n"
                "        android.content.Context dpiCtx = getContext();\n"
                "        if (dpiCtx != null && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(dpiCtx)) {\n"
                "            return ColgramSubscriptionControls.label(\n"
                "                    \"Внешний VPN активен · локальный обход на паузе\",\n"
                "                    \"External VPN active · local bypass paused\");\n"
                "        }\n"
                "        if (!org.colgram.core.ColgramDpiBypass.isBound()) return org.colgram.core.ColgramDpiBypass.upstreamStatus();"
            ),
            "ProxyListActivity show external VPN status in colgramDpiStatus (CG58)",
            marker="// colgram-cg58-dpi-external-vpn",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if "поверх выбранный транспорт" in norm_now:
        changed |= _patch_variants(
            path,
            ["всегда включён · поверх выбранный транспорт"],
            "всегда включён · поверх выбранного транспорта",
            "ProxyListActivity fix Russian grammar typo in colgramDpiStatus (CG58)",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if (
        "colgramShowStrictL3RecoverySheet();" in norm_now
        and "// colgram-cg58-dpi-row-external-vpn" not in norm_now
    ):
        changed |= _patch_variants(
            path,
            [
                (
                    "                    if (position == colgramDpiRow) {\n"
                    "                        cell.setText(ColgramSubscriptionControls.label(\"Локальный слой всегда включён\", \"Local base is always on\")\n"
                    "                                + \"\\n\" + colgramDpiStatus());\n"
                    "                        cell.setOnClickListener(v -> {\n"
                    "                            org.colgram.core.ColgramProxyManager.recheckBypassListener();\n"
                    "                            if (org.colgram.core.ColgramDpiBypass.isStrictL3WhitelistDetected()\n"
                    "                                    && !org.colgram.core.ColgramDpiBypass.isL3RelayCascadeActive()\n"
                    "                                    && org.colgram.core.ColgramDpiBypass.isL3SearchExhausted()) {\n"
                    "                                colgramShowStrictL3RecoverySheet();\n"
                    "                            } else {\n"
                    "                                ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info,\n"
                    "                                        ColgramSubscriptionControls.label(\"Перепроверка локального транспорта…\", \"Re-checking local bypass listener…\"),\n"
                    "                                        false);\n"
                    "                            }\n"
                    "                        });"
                ),
            ],
            (
                "                    if (position == colgramDpiRow) {\n"
                "                        // colgram-cg58-dpi-row-external-vpn\n"
                "                        android.content.Context dpiRowCtx = getContext();\n"
                "                        boolean dpiExtVpn = dpiRowCtx != null && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(dpiRowCtx);\n"
                "                        cell.setText(dpiExtVpn ? colgramDpiStatus()\n"
                "                                : (ColgramSubscriptionControls.label(\"Локальный слой всегда включён\", \"Local base is always on\")\n"
                "                                        + \"\\n\" + colgramDpiStatus()));\n"
                "                        cell.setOnClickListener(v -> {\n"
                "                            org.colgram.core.ColgramProxyManager.recheckBypassListener();\n"
                "                            android.content.Context tapCtx = getContext();\n"
                "                            if (tapCtx != null && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(tapCtx)) {\n"
                "                                ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info,\n"
                "                                        ColgramSubscriptionControls.label(\"Внешний VPN активен — локальный обход на паузе\", \"External VPN active — local bypass paused\"),\n"
                "                                        false);\n"
                "                            } else if (org.colgram.core.ColgramDpiBypass.isStrictL3WhitelistDetected()\n"
                "                                    && !org.colgram.core.ColgramDpiBypass.isL3RelayCascadeActive()\n"
                "                                    && org.colgram.core.ColgramDpiBypass.isL3SearchExhausted()) {\n"
                "                                colgramShowStrictL3RecoverySheet();\n"
                "                            } else {\n"
                "                                ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info,\n"
                "                                        ColgramSubscriptionControls.label(\"Перепроверка локального транспорта…\", \"Re-checking local bypass listener…\"),\n"
                "                                        false);\n"
                "                            }\n"
                "                        });"
            ),
            "ProxyListActivity show paused notice on colgramDpiRow under external VPN (CG58)",
            marker="// colgram-cg58-dpi-row-external-vpn",
            eol_patch_fn=eol_patch_fn,
        )

    norm_now, _ = _read_norm(path)
    if "REQ_SYSTEM_DPI_CONSENT" in norm_now:
        changed |= _patch_variants(
            path,
            [
                "    private boolean colgramSystemDpiPending;\n",
            ],
            (
                "    // COLGRAM_CG36_SYSDPI_CONSENT_GUARD = 1\n"
                "    private boolean colgramSystemDpiPending;\n"
                "    private boolean colgramWaitingSystemDpiConsent;\n"
                "    private long colgramSystemDpiConsentEpoch;\n"
            ),
            "ProxyListActivity add waitingSystemDpiConsent and consent epoch fields",
            marker="// COLGRAM_CG36_SYSDPI_CONSENT_GUARD = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            path,
            [
                (
                    "        if (\"running\".equals(st) || \"starting\".equals(st) || \"stopping\".equals(st)\n"
                    "                || colgramSystemDpiPending\n"
                    "                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(app)) {\n"
                    "            colgramSystemDpiPending = false;"
                ),
            ],
            (
                "        if (\"running\".equals(st) || \"starting\".equals(st) || \"stopping\".equals(st)\n"
                "                || colgramSystemDpiPending\n"
                "                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(app)) {\n"
                "            // COLGRAM_CG36_SYSDPI_CONSENT_CANCEL = 1\n"
                "            colgramWaitingSystemDpiConsent = false;\n"
                "            colgramSystemDpiPending = false;"
            ),
            "ProxyListActivity clear waitingSystemDpiConsent on toggle-off",
            marker="// COLGRAM_CG36_SYSDPI_CONSENT_CANCEL = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            path,
            [
                (
                    "            if (prepare != null) {\n"
                    "                colgramSystemDpiPending = true;\n"
                    "                startActivityForResult(prepare, REQ_SYSTEM_DPI_CONSENT);\n"
                    "                refreshWarpState();\n"
                    "            } else {\n"
                    "                startSystemDpiNow(app);\n"
                    "            }"
                ),
                (
                    "            if (prepare != null) {\n"
                    "                // COLGRAM_CG36_SYSDPI_CONSENT_START = 1\n"
                    "                colgramWaitingSystemDpiConsent = false;\n"
                    "                long consentEpoch = org.colgram.core.ColgramRouteEpoch.next();\n"
                    "                colgramSystemDpiPending = true;\n"
                    "                startActivityForResult(prepare, REQ_SYSTEM_DPI_CONSENT);\n"
                    "                colgramSystemDpiConsentEpoch = consentEpoch;\n"
                    "                colgramWaitingSystemDpiConsent = true;\n"
                    "                refreshWarpState();\n"
                    "            } else {\n"
                    "                colgramWaitingSystemDpiConsent = false;\n"
                    "                startSystemDpiNow(app);\n"
                    "            }"
                ),
            ],
            (
                "            if (prepare != null) {\n"
                "                // COLGRAM_CG36_SYSDPI_CONSENT_START = 1\n"
                "                // COLGRAM_CG64_SYSDPI_CONSENT_ORDER = 1\n"
                "                long consentEpoch = org.colgram.core.ColgramRouteEpoch.next();\n"
                "                colgramSystemDpiConsentEpoch = consentEpoch;\n"
                "                colgramWaitingSystemDpiConsent = true;\n"
                "                colgramSystemDpiPending = true;\n"
                "                try {\n"
                "                    startActivityForResult(prepare, REQ_SYSTEM_DPI_CONSENT);\n"
                "                } catch (Throwable launchErr) {\n"
                "                    colgramWaitingSystemDpiConsent = false;\n"
                "                    throw launchErr;\n"
                "                }\n"
                "                refreshWarpState();\n"
                "            } else {\n"
                "                colgramWaitingSystemDpiConsent = false;\n"
                "                startSystemDpiNow(app);\n"
                "            }"
            ),
            "ProxyListActivity set waitingSystemDpiConsent and consent epoch before startActivityForResult",
            marker="// COLGRAM_CG64_SYSDPI_CONSENT_ORDER = 1",
            eol_patch_fn=eol_patch_fn,
        )
        norm_now, _ = _read_norm(path)
        if "colgramSystemDpiExternalConfirmed" not in norm_now:
            changed |= _patch_variants(
                path,
                [
                    (
                        "    private boolean colgramWaitingSystemDpiConsent;\n"
                        "    private long colgramSystemDpiConsentEpoch;\n"
                    ),
                ],
                (
                    "    private boolean colgramWaitingSystemDpiConsent;\n"
                    "    private long colgramSystemDpiConsentEpoch;\n"
                    "    private boolean colgramSystemDpiExternalConfirmed;\n"
                ),
                "ProxyListActivity add colgramSystemDpiExternalConfirmed field (CG64.3)",
                marker="private boolean colgramSystemDpiExternalConfirmed;",
                eol_patch_fn=eol_patch_fn,
            )
        changed |= _patch_variants(
            path,
            [
                (
                    "        if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {\n"
                    "            cancelWarpFromProxyScreen();\n"
                    "        }\n"
                    "        colgramSubscription.stopForAlternativeRoute(app);\n"
                    "        try {\n"
                    "            android.content.Intent prepare = android.net.VpnService.prepare(getParentActivity());"
                ),
                (
                    "        if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {\n"
                    "            cancelWarpFromProxyScreen();\n"
                    "        }\n"
                    "        colgramSubscription.stopForAlternativeRoute(app);\n"
                    "        colgramWaitingSystemDpiConsent = false;\n"
                    "        try {\n"
                    "            android.content.Intent prepare = android.net.VpnService.prepare(getParentActivity());"
                ),
            ],
            (
                "        // COLGRAM_CG64_SYSDPI_EXT_VPN_CONFIRM = 1\n"
                "        if (!colgramSystemDpiExternalConfirmed\n"
                "                && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(app)) {\n"
                "            ColgramUiKit.showConfirmSheet(\n"
                "                    getParentActivity(),\n"
                "                    getResourceProvider(),\n"
                "                    org.telegram.messenger.R.drawable.msg_info,\n"
                "                    ColgramSubscriptionControls.label(\"Внешний VPN активен\", \"External VPN active\"),\n"
                "                    ColgramSubscriptionControls.label(\n"
                "                            \"Включение системного локального обхода займёт слот Android VPN и отключит текущий внешний VPN. Продолжить?\",\n"
                "                            \"Enabling system local bypass takes the Android VPN slot and disconnects the current external VPN. Continue?\"),\n"
                "                    ColgramSubscriptionControls.label(\"Заменить\", \"Replace\"),\n"
                "                    false,\n"
                "                    () -> {\n"
                "                        colgramSystemDpiExternalConfirmed = true;\n"
                "                        try {\n"
                "                            toggleSystemDpiFromProxyScreen();\n"
                "                        } finally {\n"
                "                            colgramSystemDpiExternalConfirmed = false;\n"
                "                        }\n"
                "                    },\n"
                "                    ColgramSubscriptionControls.label(\"Отмена\", \"Cancel\"),\n"
                "                    null\n"
                "            );\n"
                "            return;\n"
                "        }\n"
                "        if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {\n"
                "            cancelWarpFromProxyScreen();\n"
                "        }\n"
                "        colgramSubscription.stopForAlternativeRoute(app);\n"
                "        colgramWaitingSystemDpiConsent = false;\n"
                "        try {\n"
                "            android.content.Intent prepare = android.net.VpnService.prepare(getParentActivity());"
            ),
            "ProxyListActivity confirm before replacing external VPN for system DPI (CG64.3)",
            marker="// COLGRAM_CG64_SYSDPI_EXT_VPN_CONFIRM = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            path,
            [
                (
                    "        if (requestCode == REQ_SYSTEM_DPI_CONSENT) {\n"
                    "            if (resultCode == android.app.Activity.RESULT_OK && getContext() != null) {\n"
                    "                startSystemDpiNow(getContext().getApplicationContext());\n"
                    "            } else {\n"
                    "                colgramSystemDpiPending = false;\n"
                    "                refreshWarpState();\n"
                    "            }\n"
                    "            return;\n"
                    "        }"
                ),
            ],
            (
                "        if (requestCode == REQ_SYSTEM_DPI_CONSENT) {\n"
                "            // COLGRAM_CG36_SYSDPI_CONSENT_RESULT = 1\n"
                "            if (!colgramWaitingSystemDpiConsent) return;\n"
                "            colgramWaitingSystemDpiConsent = false;\n"
                "            if (!org.colgram.core.ColgramRouteEpoch.isCurrent(colgramSystemDpiConsentEpoch)) {\n"
                "                colgramSystemDpiPending = false;\n"
                "                refreshWarpState();\n"
                "                return;\n"
                "            }\n"
                "            if (resultCode == android.app.Activity.RESULT_OK && getContext() != null) {\n"
                "                startSystemDpiNow(getContext().getApplicationContext());\n"
                "            } else {\n"
                "                colgramSystemDpiPending = false;\n"
                "                refreshWarpState();\n"
                "            }\n"
                "            return;\n"
                "        }"
            ),
            "ProxyListActivity guard REQ_SYSTEM_DPI_CONSENT result with waiting flag and route epoch",
            marker="// COLGRAM_CG36_SYSDPI_CONSENT_RESULT = 1",
            eol_patch_fn=eol_patch_fn,
        )

    # CG64.3: guard VpnService.prepare in WARP explicit tap behind external VPN confirmation
    norm_now, _ = _read_norm(path)
    if "colgramWarpExternalConfirmed" not in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "    private long colgramLastWarpTapMs;\n"
                    "    private String warpUiFailure;"
                ),
            ],
            (
                "    private long colgramLastWarpTapMs;\n"
                "    private boolean colgramWarpExternalConfirmed;\n"
                "    private volatile boolean colgramWarpAllowExternalReplace;\n"
                "    private String warpUiFailure;"
            ),
            "ProxyListActivity add WARP external VPN confirmation fields (CG64.3)",
            marker="private boolean colgramWarpExternalConfirmed;",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if "// COLGRAM_CG64_WARP_EXT_VPN_CONFIRM = 1" not in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "        if (!org.colgram.core.ColgramWarpTunnel.isBackendAvailable()) {\n"
                    "            ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, \"WARP-бэкенд отсутствует в этой сборке\", true);\n"
                    "            return;\n"
                    "        }\n"
                    "        colgramSubscription.abandonConsent();"
                ),
            ],
            (
                "        if (!org.colgram.core.ColgramWarpTunnel.isBackendAvailable()) {\n"
                "            ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, \"WARP-бэкенд отсутствует в этой сборке\", true);\n"
                "            return;\n"
                "        }\n"
                "        // COLGRAM_CG64_WARP_EXT_VPN_CONFIRM = 1\n"
                "        if (!colgramWarpExternalConfirmed\n"
                "                && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(context)) {\n"
                "            ColgramUiKit.showConfirmSheet(\n"
                "                    getParentActivity(),\n"
                "                    getResourceProvider(),\n"
                "                    org.telegram.messenger.R.drawable.msg_info,\n"
                "                    ColgramSubscriptionControls.label(\"Внешний VPN активен\", \"External VPN active\"),\n"
                "                    ColgramSubscriptionControls.label(\n"
                "                            \"Включение Cloudflare WARP займёт слот Android VPN и отключит текущий внешний VPN. Продолжить?\",\n"
                "                            \"Enabling Cloudflare WARP takes the Android VPN slot and disconnects the current external VPN. Continue?\"),\n"
                "                    ColgramSubscriptionControls.label(\"Заменить\", \"Replace\"),\n"
                "                    false,\n"
                "                    () -> {\n"
                "                        colgramWarpExternalConfirmed = true;\n"
                "                        try {\n"
                "                            startWarpFromProxyScreen();\n"
                "                        } finally {\n"
                "                            colgramWarpExternalConfirmed = false;\n"
                "                        }\n"
                "                    },\n"
                "                    ColgramSubscriptionControls.label(\"Отмена\", \"Cancel\"),\n"
                "                    null\n"
                "            );\n"
                "            return;\n"
                "        }\n"
                "        colgramWarpAllowExternalReplace = colgramWarpExternalConfirmed;\n"
                "        colgramSubscription.abandonConsent();"
            ),
            "ProxyListActivity confirm before replacing external VPN for WARP (CG64.3)",
            marker="// COLGRAM_CG64_WARP_EXT_VPN_CONFIRM = 1",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if "colgramWarpAllowExternalReplace = false;" not in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "        waitingWarpConsent = -1L;\n"
                    "        warpStartPending = false;\n"
                    "        warpUiFailure = null;"
                ),
            ],
            (
                "        waitingWarpConsent = -1L;\n"
                "        colgramWarpAllowExternalReplace = false;\n"
                "        warpStartPending = false;\n"
                "        warpUiFailure = null;"
            ),
            "ProxyListActivity clear colgramWarpAllowExternalReplace on cancel (CG64.3)",
            marker="colgramWarpAllowExternalReplace = false;",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if "if (!colgramWarpAllowExternalReplace" not in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "        if (getParentActivity() == null) {\n"
                    "            cancelWarpFromProxyScreen();\n"
                    "            return;\n"
                    "        }\n"
                    "        try {\n"
                    "            android.content.Intent prepare = android.net.VpnService.prepare(getParentActivity());"
                ),
            ],
            (
                "        if (getParentActivity() == null) {\n"
                "            cancelWarpFromProxyScreen();\n"
                "            return;\n"
                "        }\n"
                "        // COLGRAM_CG64_WARP_PREPARE_GUARD = 1\n"
                "        if (!colgramWarpAllowExternalReplace\n"
                "                && getContext() != null\n"
                "                && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(getContext())) {\n"
                "            cancelWarpFromProxyScreen();\n"
                "            ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info,\n"
                "                    ColgramSubscriptionControls.label(\n"
                "                            \"Активен внешний VPN — запуск WARP отменён\",\n"
                "                            \"External VPN active — WARP start cancelled\"),\n"
                "                    false);\n"
                "            return;\n"
                "        }\n"
                "        try {\n"
                "            android.content.Intent prepare = android.net.VpnService.prepare(getParentActivity());"
            ),
            "ProxyListActivity guard VpnService.prepare against external VPN (CG64.3)",
            marker="// COLGRAM_CG64_WARP_PREPARE_GUARD = 1",
            eol_patch_fn=eol_patch_fn,
        )
    norm_now, _ = _read_norm(path)
    if "if (currentToken) {\n                    warpStartPending = false;\n                    colgramWarpAllowExternalReplace = false;\n                }" not in norm_now:
        changed |= _patch_variants(
            path,
            [
                (
                    "            if (!currentToken || !org.colgram.core.ColgramRouteEpoch.isCurrent(warpRouteEpoch)) {\n"
                    "                if (currentToken) warpStartPending = false;\n"
                    "                refreshWarpState();\n"
                    "                return;\n"
                    "            }\n"
                    "            warpStartPending = false;"
                ),
            ],
            (
                "            if (!currentToken || !org.colgram.core.ColgramRouteEpoch.isCurrent(warpRouteEpoch)) {\n"
                "                if (currentToken) {\n"
                "                    warpStartPending = false;\n"
                "                    colgramWarpAllowExternalReplace = false;\n"
                "                }\n"
                "                refreshWarpState();\n"
                "                return;\n"
                "            }\n"
                "            warpStartPending = false;\n"
                "            colgramWarpAllowExternalReplace = false;"
            ),
            "ProxyListActivity clear colgramWarpAllowExternalReplace on complete (CG64.3)",
            marker="colgramWarpAllowExternalReplace = false;\n                }\n                refreshWarpState();",
            eol_patch_fn=eol_patch_fn,
        )

    return changed


def apply(repo_path: str, eol_patch_fn=None, patch_file_eol=None) -> bool:
    """Apply all CG36 WARP state-machine and UI button patches."""
    fn = eol_patch_fn if eol_patch_fn is not None else patch_file_eol
    return _patch_proxy_list_warp_ui(repo_path, fn)


apply_cg36_warp_ui_patches = apply

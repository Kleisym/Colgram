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

    # 1. Debounce timestamp field
    changed |= _patch_variants(
        path,
        [
            (
                "    private long warpRouteEpoch = -1L;\n"
                "    private String warpUiFailure;"
            ),
        ],
        (
            "    private long warpRouteEpoch = -1L;\n"
            "    private long colgramLastWarpTapMs;\n"
            "    private String warpUiFailure;"
        ),
        "ProxyListActivity add colgramLastWarpTapMs field (CG36)",
        marker="colgramLastWarpTapMs",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. colgramRouteRefresh live verification + active/reconnecting sync
    changed |= _patch_variants(
        path,
        [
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
        "ProxyListActivity colgramRouteRefresh live WARP verification (CG36)",
        marker="// COLGRAM_CG36_WARP_POLL_SYNC = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. colgramSeedLastRouteState live verification
    changed |= _patch_variants(
        path,
        [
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
            "        org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());\n"
            "        colgramLastProxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();\n"
            "        colgramLastWarpDesired = org.colgram.core.ColgramConfig.isWarpEnabled()\n"
            "                || warpStartPending\n"
            "                || org.colgram.core.ColgramWarpTunnel.isUp()\n"
            "                || org.colgram.core.ColgramWarpTunnel.isReconnecting();"
        ),
        "ProxyListActivity colgramSeedLastRouteState live WARP sync (CG36)",
        marker="// COLGRAM_CG36_WARP_SEED_SYNC = 1",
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
        "        org.colgram.core.ColgramWarpTunnel.verifyLiveState(getContext());\n"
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
        "                org.colgram.core.ColgramWarpTunnel.engageBypassFailover(context, error, true);\n"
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
        "        return failure == null || failure.isEmpty() ? \"выключен\" : \"ошибка: \" + failure;\n"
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

    # 10. CG40 WARP direct-TUN detach verification on already-CG36-patched ProxyListActivity
    changed |= _patch_variants(
        path,
        [
            (
                "                org.colgram.core.ColgramProxyManager.disableProxy(context);\n"
                "                if (!warpRequested(token)) {\n"
                "                    warpOperationsGate.finish(token);\n"
                "                    return;\n"
                "                }\n"
                "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch);"
            ),
        ],
        (
            "                // COLGRAM_CG40_WARP_DIRECT_TUN = 1\n"
            "                org.colgram.core.ColgramProxyManager.disableProxy(context);\n"
            "                if (!warpRequested(token)) {\n"
            "                    warpOperationsGate.finish(token);\n"
            "                    return;\n"
            "                }\n"
            "                org.colgram.core.ColgramWarpTunnel.bringUp(context, routeEpoch);\n"
            "                if (org.colgram.core.ColgramWarpTunnel.isUp() && warpRequested(token)) {\n"
            "                    org.colgram.core.ColgramProxyManager.onOverlayTransportChanged(context, routeEpoch);\n"
            "                }"
        ),
        "ProxyListActivity WARP direct-TUN detach after bringUp (CG40)",
        marker="// COLGRAM_CG40_WARP_DIRECT_TUN = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def apply(repo_path: str, eol_patch_fn=None, patch_file_eol=None) -> bool:
    """Apply all CG36 WARP state-machine and UI button patches."""
    fn = eol_patch_fn if eol_patch_fn is not None else patch_file_eol
    return _patch_proxy_list_warp_ui(repo_path, fn)


apply_cg36_warp_ui_patches = apply

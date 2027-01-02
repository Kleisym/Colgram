# -*- coding: utf-8 -*-
"""CG78 Proxy & Bypass route-exclusivity, saved-proxy restore, and link-check patches.

Strictly 2-pass idempotent, EOL-preserving, pure-LF module raising RuntimeError
on any missing anchor (zero silent skips).

Patches:
1. ProxyListActivity.java:
   - Add colgramResetWarpUiForProxySwitch() (resets UI state without double-bumping
     ColgramRouteEpoch or clearing warpEnabled before selectUserProxyForEpoch owns it).
   - useProxyRow ON branch: restore non-loopback SharedConfig.currentProxy before
     falling back to selectPublicProxy(getContext()), and reset WARP UI without racing.
   - proxyStartRow..proxyEndRow click: use colgramResetWarpUiForProxySwitch().
   - rotationRow click: prevent stock ProxyRotationController from bypassing ColgramProxyManager.
   - startSystemDpiNow(): synchronously disable active remote proxy before starting System-DPI VPN.
2. SharedConfig.java:
   - deleteProxy(): clear proxy keys across all 5 account slots (mainconfig..mainconfig4).
3. AndroidUtilities.java:
   - showProxyAlert(): add a 10s timeout guard so link checks never hang on "Проверка...".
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
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(new_norm.replace("\n", eol))
    return True


def _patch_once(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    marker: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        raise RuntimeError(f"cg78_pin_and_proxy_patches: missing file {path} for {label}")
    norm, eol = _read_norm(path)
    marker_norm = marker.replace("\r\n", "\n")
    new_norm = replacement.replace("\r\n", "\n")
    if marker_norm in norm or new_norm in norm:
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if _tlm.is_replacement_present(norm, new_norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, old_norm, new_norm)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, label))
            return _write_if_changed(path, norm, norm.replace(m_old, m_new, 1), eol)
    raise RuntimeError(f"cg78_pin_and_proxy_patches: missing anchor for {label} in {path}")


def _patch_proxy_list_activity(repo_path: str, eol_patch_fn) -> int:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ProxyListActivity.java"
    )
    changed = 0

    if _patch_once(
        path,
        ["    private void cancelWarpFromProxyScreen() {"],
        """    private void colgramResetWarpUiForProxySwitch() {
        // COLGRAM_CG78_WARP_UI_RESET = 1
        // Let ColgramProxyManager.selectUserProxyForEpoch() own the route epoch,
        // warpEnabled teardown, and TUN stop wait so teardown never races verification.
        warpOperationsGate.cancel();
        waitingWarpConsent = -1L;
        colgramWarpAllowExternalReplace = false;
        warpStartPending = false;
        warpUiFailure = null;
        refreshWarpState();
    }

    private void cancelWarpFromProxyScreen() {""",
        "ProxyListActivity add colgramResetWarpUiForProxySwitch (CG78)",
        "COLGRAM_CG78_WARP_UI_RESET = 1",
        eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            """                } else {
                    colgramSubscription.stopForAlternativeRoute(getContext());
                    if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {
                        cancelWarpFromProxyScreen();
                    }
                    org.colgram.core.ColgramProxyManager.selectPublicProxy(getContext());
                }"""
        ],
        """                } else {
                    // COLGRAM_CG78_USE_PROXY_SAVED = 1
                    colgramSubscription.stopForAlternativeRoute(getContext());
                    if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {
                        colgramResetWarpUiForProxySwitch();
                    }
                    SharedConfig.ProxyInfo colgramSaved = SharedConfig.currentProxy;
                    String colgramSavedAddr = (colgramSaved != null && colgramSaved.settings != null)
                            ? colgramSaved.settings.getAddress() : null;
                    String colgramSavedTrim = colgramSavedAddr != null ? colgramSavedAddr.trim() : "";
                    boolean colgramHasSavedRemote = !colgramSavedTrim.isEmpty()
                            && !"127.0.0.1".equals(colgramSavedTrim)
                            && !"localhost".equalsIgnoreCase(colgramSavedTrim)
                            && !"::1".equals(colgramSavedTrim);
                    if (colgramHasSavedRemote) {
                        ProxySettings colgramSavedSettings = colgramSaved.settings;
                        org.colgram.core.ColgramProxyManager.selectUserProxy(getContext(),
                                colgramSavedSettings.getAddress(), colgramSavedSettings.getPort(),
                                colgramSavedSettings.getSecret(),
                                ProxySettings.typeToInt(colgramSavedSettings.getType()),
                                colgramSavedSettings.getUser(), colgramSavedSettings.getPassword());
                    } else {
                        org.colgram.core.ColgramProxyManager.selectPublicProxy(getContext());
                    }
                }""",
        "ProxyListActivity useProxyRow restore saved proxy first (CG78)",
        "COLGRAM_CG78_USE_PROXY_SAVED = 1",
        eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            """            } else if (position == rotationRow) {
                SharedConfig.proxyRotationEnabled = !SharedConfig.proxyRotationEnabled;
                TextCheckCell textCheckCell = (TextCheckCell) view;
                textCheckCell.setChecked(SharedConfig.proxyRotationEnabled);
                SharedConfig.saveConfig();

                updateRows(true);"""
        ],
        """            } else if (position == rotationRow) {
                // COLGRAM_CG78_ROTATION_GUARD = 1
                SharedConfig.proxyRotationEnabled = false;
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(false);
                }
                SharedConfig.saveConfig();
                ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info,
                        "Автопереключение прокси управляется Colgram автоматически", false);
                updateRows(true);""",
        "ProxyListActivity guard rotationRow against stock controller race (CG78)",
        "COLGRAM_CG78_ROTATION_GUARD = 1",
        eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            """                SharedConfig.ProxyInfo info = proxyList.get(position - proxyStartRow);
                colgramSubscription.stopForAlternativeRoute(getContext());
                if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {
                    cancelWarpFromProxyScreen();
                }"""
        ],
        """                SharedConfig.ProxyInfo info = proxyList.get(position - proxyStartRow);
                // COLGRAM_CG78_NODE_WARP_RESET = 1
                colgramSubscription.stopForAlternativeRoute(getContext());
                if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {
                    colgramResetWarpUiForProxySwitch();
                }""",
        "ProxyListActivity proxy row click uses colgramResetWarpUiForProxySwitch (CG78)",
        "COLGRAM_CG78_NODE_WARP_RESET = 1",
        eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            """                if (!org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 3000L)) {
                    err = "VPN_TEARDOWN_TIMEOUT";
                } else if (org.colgram.core.ColgramRouteEpoch.isCurrent(startEpoch)) {
                    org.colgram.core.ColgramCallSocksTunnel.startSystemDpi(app);
                }"""
        ],
        """                if (!org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 3000L)) {
                    err = "VPN_TEARDOWN_TIMEOUT";
                } else if (org.colgram.core.ColgramRouteEpoch.isCurrent(startEpoch)) {
                    // COLGRAM_CG78_SYSDPI_DISABLE_PROXY = 1
                    if (org.colgram.core.ColgramProxyManager.isExternalRemoteProxyActive()) {
                        org.colgram.core.ColgramProxyManager.disableProxySync(app);
                        org.colgram.core.ColgramProxyManager.notifyProxySettingsChanged();
                    }
                    org.colgram.core.ColgramCallSocksTunnel.startSystemDpi(app);
                }""",
        "ProxyListActivity startSystemDpiNow disables active remote proxy (CG78)",
        "COLGRAM_CG78_SYSDPI_DISABLE_PROXY = 1",
        eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_shared_config(repo_path: str, eol_patch_fn) -> int:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "SharedConfig.java"
    )
    if _patch_once(
        path,
        [
            """    public static void deleteProxy(ProxyInfo proxyInfo) {
        if (currentProxy == proxyInfo) {
            currentProxy = null;
            SharedPreferences preferences = MessagesController.getGlobalMainSettings();
            boolean enabled = preferences.getBoolean("proxy_enabled", false);
            SharedPreferences.Editor editor = preferences.edit();
            editor.putString("proxy_ip", "");
            editor.putString("proxy_pass", "");
            editor.putString("proxy_user", "");
            editor.putString("proxy_secret", "");
            editor.putInt("proxy_type", 0);
            editor.putInt("proxy_port", 1080);
            editor.putBoolean("proxy_enabled", false);
            editor.apply();
            if (enabled) {
                ConnectionsManager.setProxySettings(false, null);
                org.colgram.core.ColgramProxyManager.onTelegramProxyCleared();
            }
        }"""
        ],
        """    public static void deleteProxy(ProxyInfo proxyInfo) {
        if (currentProxy == proxyInfo) {
            // COLGRAM_CG78_DELETE_PROXY_ALL_ACCOUNTS = 1
            currentProxy = null;
            SharedPreferences preferences = MessagesController.getGlobalMainSettings();
            boolean enabled = preferences.getBoolean("proxy_enabled", false);
            for (int colgramSlot = 0; colgramSlot < 5; colgramSlot++) {
                SharedPreferences slotPrefs = ApplicationLoader.applicationContext.getSharedPreferences(
                        colgramSlot == 0 ? "mainconfig" : "mainconfig" + colgramSlot,
                        android.content.Context.MODE_PRIVATE);
                if (slotPrefs.getBoolean("proxy_enabled", false)) {
                    enabled = true;
                }
                SharedPreferences.Editor editor = slotPrefs.edit();
                editor.putString("proxy_ip", "");
                editor.putString("proxy_pass", "");
                editor.putString("proxy_user", "");
                editor.putString("proxy_secret", "");
                editor.putInt("proxy_type", 0);
                editor.putInt("proxy_port", 1080);
                editor.putBoolean("proxy_enabled", false);
                editor.apply();
            }
            if (enabled) {
                ConnectionsManager.setProxySettings(false, null);
                org.colgram.core.ColgramProxyManager.onTelegramProxyCleared();
            }
        }""",
        "SharedConfig.deleteProxy clears all 5 account slots (CG78)",
        "COLGRAM_CG78_DELETE_PROXY_ALL_ACCOUNTS = 1",
        eol_patch_fn,
    ):
        return 1
    return 0


def _patch_android_utilities(repo_path: str, eol_patch_fn) -> int:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "AndroidUtilities.java"
    )
    if _patch_once(
        path,
        [
            """                checking[0] = true;
                statusTextView[0].setText(getString(R.string.ProxyBottomSheetChecking) + "...");
                statusTextView[0].clear();
                try {
                    ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(settings, time -> AndroidUtilities.runOnUIThread(() -> {
                        checking[0] = false;
                        if (time == -1) {
                            statusTextView[0].setText(getString(R.string.Unavailable));
                            ThemeBind.textColor(statusTextView[0], Theme.key_text_RedRegular);
                        } else {
                            statusTextView[0].setText(LocaleController.formatString(R.string.Ping2, time));
                            ThemeBind.textColor(statusTextView[0], Theme.key_windowBackgroundWhiteGreenText);
                        }
                    }));
                } catch (NumberFormatException ignored) {
                    checking[0] = false;
                    statusTextView[0].setText(getString(R.string.Unavailable));
                    ThemeBind.textColor(statusTextView[0], Theme.key_text_RedRegular);
                }"""
        ],
        """                // COLGRAM_CG78_PROXY_ALERT_TIMEOUT = 1
                checking[0] = true;
                statusTextView[0].setText(getString(R.string.ProxyBottomSheetChecking) + "...");
                statusTextView[0].clear();
                final java.util.concurrent.atomic.AtomicBoolean colgramCheckDone = new java.util.concurrent.atomic.AtomicBoolean(false);
                final Runnable colgramCheckTimeout = () -> {
                    if (!colgramCheckDone.compareAndSet(false, true)) {
                        return;
                    }
                    checking[0] = false;
                    statusTextView[0].setText(getString(R.string.Unavailable));
                    ThemeBind.textColor(statusTextView[0], Theme.key_text_RedRegular);
                };
                AndroidUtilities.runOnUIThread(colgramCheckTimeout, 10_000L);
                try {
                    ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(settings, time -> AndroidUtilities.runOnUIThread(() -> {
                        AndroidUtilities.cancelRunOnUIThread(colgramCheckTimeout);
                        if (!colgramCheckDone.compareAndSet(false, true)) {
                            return;
                        }
                        checking[0] = false;
                        if (time == -1) {
                            statusTextView[0].setText(getString(R.string.Unavailable));
                            ThemeBind.textColor(statusTextView[0], Theme.key_text_RedRegular);
                        } else {
                            statusTextView[0].setText(LocaleController.formatString(R.string.Ping2, time));
                            ThemeBind.textColor(statusTextView[0], Theme.key_windowBackgroundWhiteGreenText);
                        }
                    }));
                } catch (NumberFormatException ignored) {
                    AndroidUtilities.cancelRunOnUIThread(colgramCheckTimeout);
                    if (colgramCheckDone.compareAndSet(false, true)) {
                        checking[0] = false;
                        statusTextView[0].setText(getString(R.string.Unavailable));
                        ThemeBind.textColor(statusTextView[0], Theme.key_text_RedRegular);
                    }
                }""",
        "AndroidUtilities.showProxyAlert 10s check timeout guard (CG78)",
        "COLGRAM_CG78_PROXY_ALERT_TIMEOUT = 1",
        eol_patch_fn,
    ):
        return 1
    return 0


def apply(repo_path: str, eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None) -> int:
    total = 0
    total += _patch_proxy_list_activity(repo_path, eol_patch_fn)
    total += _patch_shared_config(repo_path, eol_patch_fn)
    total += _patch_android_utilities(repo_path, eol_patch_fn)
    return total

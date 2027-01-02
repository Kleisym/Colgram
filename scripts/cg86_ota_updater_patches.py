#!/usr/bin/env python3
"""CG86 OTA auto-updater patches for ApplicationLoader.java and LaunchActivity.java.

Fixes all in-app OTA scheduling/dialog bugs with strict 2-pass idempotency and EOL preservation:
  - ApplicationLoader.java: remove conflicting 4h/24h double-throttle so ColgramUpdater owns
    the single 6h/24h cadence, and add a 12h periodic check hook safe for 24/7 foreground-service
    processes (on Utilities.globalQueue, never retaining Activity references).
  - LaunchActivity.java:
      * Replace one-shot boolean colgramOtaDialogShown with version-keyed colgramOtaDialogShownTag.
      * Consume PendingUpdate ONLY inside showColgramPendingUpdateDialog after !isFinishing() && !isDestroyed().
      * Pass 2-arg extractSha256FromText(releaseNotes, assetName) on manual checkAppUpdate(force=true).
      * Handle colgram_open_ota_install=true intent extra to invoke resumePendingInstallIfAllowed(this).
      * Trigger auto-check in onResume() (ColgramUpdater enforces the 6h/24h cadence & thermal gates).
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_norm(path: str, norm: str, eol: str) -> bool:
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(norm.replace("\n", eol))
    return True


def _patch_once(
    path: str,
    targets: Sequence[str],
    replacement: str,
    description: str,
    marker: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(path, targets[0], replacement, description))
        return False
    norm, eol = _read_norm(path)
    if marker in norm:
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    _repl_n = replacement.replace("\r\n", "\n")
    for tgt in targets:
        tgt_n = tgt.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, tgt_n, _repl_n)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, description))
            updated = norm.replace(m_old, m_new, 1)
            return _write_norm(path, updated, eol)
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, targets[0], replacement, description))
    return False


def _patch_application_loader(repo_path: str, eol_patch_fn=None) -> int:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "ApplicationLoader.java",
    )
    changed = 0

    old_cg44_block = """            // Colgram: throttled background OTA update check (every 4h Wi-Fi/charging, 24h metered LTE, deferred while hot)
            try {
                // colgram-cg44-ota-cellular-thermal-defer
                long nowMs = System.currentTimeMillis();
                boolean colgramOtaWifiOrCharging = ApplicationLoader.isConnectedToWiFi()
                        || org.colgram.core.ColgramPowerGuard.isCharging(ApplicationLoader.applicationContext);
                long colgramOtaIntervalMs = colgramOtaWifiOrCharging ? (4L * 60L * 60L * 1000L) : (24L * 60L * 60L * 1000L);
                if (!org.colgram.core.ColgramPowerGuard.isThermalThrottled(ApplicationLoader.applicationContext)
                        && nowMs - org.colgram.core.ColgramConfig.getLastAutoUpdateCheckMs() > colgramOtaIntervalMs) {
                    org.colgram.core.ColgramUpdater.checkForUpdatesIfEnabled(BuildVars.BUILD_VERSION_STRING, new org.colgram.core.ColgramUpdater.UpdateCheckCallback() {
                        @Override
                        public void onUpdateAvailable(String newVersion, String releaseNotes, String downloadUrl) {
                            org.colgram.core.ColgramConfig.setLastAutoUpdateCheckMs(System.currentTimeMillis());
                            FileLog.d("Colgram OTA update available: " + newVersion + " -> " + downloadUrl);
                            AndroidUtilities.runOnUIThread(() -> {
                                if (org.telegram.ui.LaunchActivity.instance != null) {
                                    org.telegram.ui.LaunchActivity.instance.checkPendingColgramOtaUpdate();
                                }
                            });
                        }
                        @Override
                        public void onUpToDate() {
                            org.colgram.core.ColgramConfig.setLastAutoUpdateCheckMs(System.currentTimeMillis());
                        }
                        @Override
                        public void onError(String error) {}
                    });
                }
            } catch (Throwable ignore) {
            }"""

    old_legacy_block = """            // Colgram: throttled background OTA update check (every 4 hours when auto-update is enabled)
            try {
                long nowMs = System.currentTimeMillis();
                if (nowMs - org.colgram.core.ColgramConfig.getLastAutoUpdateCheckMs() > 4L * 60L * 60L * 1000L) {
                    org.colgram.core.ColgramUpdater.checkForUpdatesIfEnabled(BuildVars.BUILD_VERSION_STRING, new org.colgram.core.ColgramUpdater.UpdateCheckCallback() {
                        @Override
                        public void onUpdateAvailable(String newVersion, String releaseNotes, String downloadUrl) {
                            org.colgram.core.ColgramConfig.setLastAutoUpdateCheckMs(System.currentTimeMillis());
                            FileLog.d("Colgram OTA update available: " + newVersion + " -> " + downloadUrl);
                            AndroidUtilities.runOnUIThread(() -> {
                                if (org.telegram.ui.LaunchActivity.instance != null) {
                                    org.telegram.ui.LaunchActivity.instance.checkPendingColgramOtaUpdate();
                                }
                            });
                        }
                        @Override
                        public void onUpToDate() {
                            org.colgram.core.ColgramConfig.setLastAutoUpdateCheckMs(System.currentTimeMillis());
                        }
                        @Override
                        public void onError(String error) {}
                    });
                }
            } catch (Throwable ignore) {
            }"""

    new_block = """            // Colgram: single OTA cadence owned by ColgramUpdater (6h Wi-Fi/charging, 24h metered; thermal/cool-lock gated)
            try {
                // COLGRAM_CG86_SINGLE_OTA_CADENCE = 1
                // colgram-cg44-ota-cellular-thermal-defer
                colgramRunAutoOtaCheck();
                colgramSchedulePeriodicOtaCheck();
            } catch (Throwable ignore) {
            }"""

    if _patch_once(
        path,
        [old_cg44_block, old_legacy_block],
        new_block,
        "ApplicationLoader.java delegate OTA cadence to ColgramUpdater & schedule 12h periodic check (CG86)",
        marker="COLGRAM_CG86_SINGLE_OTA_CADENCE = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    helper_anchor = "    private final Runnable debugEverySecondChecks = () -> AndroidUtilities.runOnUIThread(() -> {"
    helper_replacement = """    // COLGRAM_CG86_PERIODIC_OTA = 1
    private static final long COLGRAM_CG86_PERIODIC_OTA_MS = 12L * 60L * 60L * 1000L;
    private static final Runnable colgramPeriodicOtaRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                colgramRunAutoOtaCheck();
            } catch (Throwable ignore) {
            } finally {
                colgramSchedulePeriodicOtaCheck();
            }
        }
    };

    private static void colgramRunAutoOtaCheck() {
        try {
            // COLGRAM_CG86_OTA_THERMAL_GUARD = 1
            if (org.colgram.core.ColgramPowerGuard.isThermalThrottled(ApplicationLoader.applicationContext)) {
                return;
            }
            org.colgram.core.ColgramUpdater.checkForUpdatesIfEnabled(BuildVars.BUILD_VERSION_STRING, new org.colgram.core.ColgramUpdater.UpdateCheckCallback() {
                @Override
                public void onUpdateAvailable(String newVersion, String releaseNotes, String downloadUrl) {
                    FileLog.d("Colgram OTA update available: " + newVersion + " -> " + downloadUrl);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (org.telegram.ui.LaunchActivity.instance != null) {
                            org.telegram.ui.LaunchActivity.instance.checkPendingColgramOtaUpdate();
                        }
                    });
                }

                @Override
                public void onUpToDate() {}

                @Override
                public void onError(String error) {}
            });
        } catch (Throwable ignore) {
        }
    }

    private static void colgramSchedulePeriodicOtaCheck() {
        try {
            Utilities.globalQueue.cancelRunnable(colgramPeriodicOtaRunnable);
            Utilities.globalQueue.postRunnable(colgramPeriodicOtaRunnable, COLGRAM_CG86_PERIODIC_OTA_MS);
        } catch (Throwable ignore) {
        }
    }

    private final Runnable debugEverySecondChecks = () -> AndroidUtilities.runOnUIThread(() -> {"""

    if _patch_once(
        path,
        [helper_anchor],
        helper_replacement,
        "ApplicationLoader.java add 12h foreground-service-safe periodic OTA check hook (CG86)",
        marker="COLGRAM_CG86_PERIODIC_OTA = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "    private static void colgramRunAutoOtaCheck() {\n"
            "        try {\n"
            "            org.colgram.core.ColgramUpdater.checkForUpdatesIfEnabled(",
        ],
        "    private static void colgramRunAutoOtaCheck() {\n"
        "        try {\n"
        "            // COLGRAM_CG86_OTA_THERMAL_GUARD = 1\n"
        "            if (org.colgram.core.ColgramPowerGuard.isThermalThrottled(ApplicationLoader.applicationContext)) {\n"
        "                return;\n"
        "            }\n"
        "            org.colgram.core.ColgramUpdater.checkForUpdatesIfEnabled(",
        "ApplicationLoader.java restore OTA thermal throttle guard inside colgramRunAutoOtaCheck (CG86)",
        marker="COLGRAM_CG86_OTA_THERMAL_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_launch_activity(repo_path: str, eol_patch_fn=None) -> int:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "LaunchActivity.java",
    )
    changed = 0

    # 1. Key colgramOtaDialogShownTag by pending.version and consume PendingUpdate ONLY after !isFinishing() && !isDestroyed()
    old_dialog_block = """    private boolean colgramOtaDialogShown;
    public void checkPendingColgramOtaUpdate() {
        if (colgramOtaDialogShown || !org.colgram.core.ColgramConfig.isAutoUpdateEnabled()) {
            return;
        }
        BaseFragment current = actionBarLayout == null ? null : actionBarLayout.getLastFragment();
        if (current instanceof IntroActivity || current instanceof LoginActivity) {
            return;
        }
        if (layersActionBarLayout != null) {
            BaseFragment layerTop = layersActionBarLayout.getLastFragment();
            if (layerTop instanceof IntroActivity || layerTop instanceof LoginActivity) {
                return;
            }
        }
        org.colgram.core.ColgramUpdater.PendingUpdate pending = org.colgram.core.ColgramUpdater.consumePendingUpdate();
        if (pending != null) {
            colgramOtaDialogShown = true;
            AndroidUtilities.runOnUIThread(() -> showColgramPendingUpdateDialog(pending), 900L);
        }
    }

    private void showColgramPendingUpdateDialog(org.colgram.core.ColgramUpdater.PendingUpdate pending) {
        if (pending == null || isFinishing() || isDestroyed()) {
            return;
        }"""

    new_dialog_block = """    private String colgramOtaDialogShownTag; // COLGRAM_CG86_OTA_SHOWN_TAG = 1
    public void checkPendingColgramOtaUpdate() {
        if (!org.colgram.core.ColgramConfig.isAutoUpdateEnabled()) {
            return;
        }
        BaseFragment current = actionBarLayout == null ? null : actionBarLayout.getLastFragment();
        if (current instanceof IntroActivity || current instanceof LoginActivity) {
            return;
        }
        if (layersActionBarLayout != null) {
            BaseFragment layerTop = layersActionBarLayout.getLastFragment();
            if (layerTop instanceof IntroActivity || layerTop instanceof LoginActivity) {
                return;
            }
        }
        org.colgram.core.ColgramUpdater.PendingUpdate pending = org.colgram.core.ColgramUpdater.getPendingUpdate();
        if (pending == null || pending.version == null || pending.version.equals(colgramOtaDialogShownTag)) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> showColgramPendingUpdateDialog(pending), 900L);
    }

    private void showColgramPendingUpdateDialog(org.colgram.core.ColgramUpdater.PendingUpdate pending) {
        if (pending == null || isFinishing() || isDestroyed()) {
            return;
        }
        org.colgram.core.ColgramUpdater.PendingUpdate livePending = org.colgram.core.ColgramUpdater.getPendingUpdate();
        if (livePending != null && livePending.version != null && livePending.version.equals(pending.version)) {
            org.colgram.core.ColgramUpdater.consumePendingUpdate();
        }
        colgramOtaDialogShownTag = pending.version;"""

    if _patch_once(
        path,
        [old_dialog_block],
        new_dialog_block,
        "LaunchActivity.java key colgramOtaDialogShownTag by version & consume PendingUpdate safely (CG86)",
        marker="COLGRAM_CG86_OTA_SHOWN_TAG = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 2. Pass 2-arg extractSha256FromText(releaseNotes, assetName) on manual OTA check
    old_sha = """                        org.colgram.core.ColgramUpdater.PendingUpdate pending = org.colgram.core.ColgramUpdater.getPendingUpdate();
                        String expectedSha = (pending != null && pending.expectedSha256 != null)
                                ? pending.expectedSha256
                                : org.colgram.core.ColgramUpdater.extractSha256FromText(releaseNotes);"""
    new_sha = """                        org.colgram.core.ColgramUpdater.PendingUpdate pending = org.colgram.core.ColgramUpdater.getPendingUpdate();
                        String colgramAssetName = null;
                        if (downloadUrl != null && !downloadUrl.isEmpty()) {
                            int qIdx = downloadUrl.indexOf('?');
                            String cleanDl = qIdx >= 0 ? downloadUrl.substring(0, qIdx) : downloadUrl;
                            int sIdx = cleanDl.lastIndexOf('/');
                            if (sIdx >= 0 && sIdx + 1 < cleanDl.length()) {
                                colgramAssetName = cleanDl.substring(sIdx + 1);
                            }
                        }
                        String expectedSha = (pending != null && pending.expectedSha256 != null)
                                ? pending.expectedSha256
                                : org.colgram.core.ColgramUpdater.extractSha256FromText(releaseNotes, colgramAssetName); // COLGRAM_CG86_TWO_ARG_SHA = 1"""

    if _patch_once(
        path,
        [old_sha],
        new_sha,
        "LaunchActivity.java use 2-arg extractSha256FromText(releaseNotes, assetName) (CG86)",
        marker="COLGRAM_CG86_TWO_ARG_SHA = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 3. Handle colgram_open_ota_install=true intent extra
    old_intent_anchor = """        // colgram-cg75-open-koliti-extra"""
    new_intent_block = """        // COLGRAM_CG86_OPEN_OTA_INSTALL = 1
        if (intent != null && intent.getBooleanExtra(org.colgram.core.ColgramUpdater.EXTRA_OPEN_OTA_INSTALL, false)) {
            intent.removeExtra(org.colgram.core.ColgramUpdater.EXTRA_OPEN_OTA_INSTALL);
            org.colgram.core.ColgramUpdater.resumePendingInstallIfAllowed(this);
        }
        // colgram-cg75-open-koliti-extra"""

    if _patch_once(
        path,
        [old_intent_anchor],
        new_intent_block,
        "LaunchActivity.java handle colgram_open_ota_install intent extra (CG86)",
        marker="COLGRAM_CG86_OPEN_OTA_INSTALL = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 4. Trigger auto-check in onResume() (ColgramUpdater enforces the 6h Wi-Fi/charging & 24h metered cadence)
    old_resume_block = """        checkAppUpdate(false, null);
        checkPendingColgramOtaUpdate();
        org.colgram.core.ColgramUpdater.resumePendingInstallIfAllowed(this);"""
    new_resume_block = """        checkAppUpdate(false, null);
        checkPendingColgramOtaUpdate();
        // COLGRAM_CG86_ONRESUME_OTA_CHECK = 1
        org.colgram.core.ColgramUpdater.checkForUpdatesIfEnabled(BuildVars.BUILD_VERSION_STRING, new org.colgram.core.ColgramUpdater.UpdateCheckCallback() {
            @Override
            public void onUpdateAvailable(String newVersion, String releaseNotes, String downloadUrl) {
                if (!isFinishing() && !isDestroyed()) {
                    checkPendingColgramOtaUpdate();
                }
            }

            @Override
            public void onUpToDate() {}

            @Override
            public void onError(String error) {}
        });
        org.colgram.core.ColgramUpdater.resumePendingInstallIfAllowed(this);"""

    if _patch_once(
        path,
        [old_resume_block],
        new_resume_block,
        "LaunchActivity.java trigger ColgramUpdater auto-check in onResume when >6h elapsed (CG86)",
        marker="COLGRAM_CG86_ONRESUME_OTA_CHECK = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def apply(repo_path: str, eol_patch_fn=None) -> int:
    """Apply CG86 OTA auto-updater patches across ApplicationLoader and LaunchActivity."""
    changes = 0
    changes += _patch_application_loader(repo_path, eol_patch_fn=eol_patch_fn)
    changes += _patch_launch_activity(repo_path, eol_patch_fn=eol_patch_fn)
    return changes

"""Track A Telegram-Src patches for bypass stability, background sync, reactions, and media loading."""
from __future__ import annotations

import os
import re


def _patch_eol_variants(eol_patch_fn, filepath: str, anchors: list[str], replacement: str, desc: str, superseded_marker: str | tuple[str, ...] = "") -> None:
    """Apply an idempotent EOL-normalized patch matching whichever anchor state the target file holds."""
    if os.path.exists(filepath):
        with open(filepath, "r", encoding="utf-8", errors="ignore") as f:
            norm = f.read().replace("\r\n", "\n")
        try:
            import tlgen_migrate as _tlm
        except ImportError:
            from scripts import tlgen_migrate as _tlm
        if superseded_marker and _tlm.is_marker_present(norm, superseded_marker):
            return
        _repl_n = replacement.replace("\r\n", "\n")
        if _repl_n.strip() in norm or _tlm.is_replacement_present(norm, _repl_n.strip()):
            return
        for anchor in anchors:
            matched = _tlm.find_matching_anchor(norm, anchor.replace("\r\n", "\n"), _repl_n)
            if matched is not None:
                eol_patch_fn(filepath, matched[0], matched[1], desc)
                return
    eol_patch_fn(filepath, anchors[-1], replacement, desc)


def _safe_patch_eol_variants(eol_patch_fn, filepath: str, anchors: list[str], replacement: str, desc: str, superseded_marker: str | tuple[str, ...] = "") -> None:
    """Apply _patch_eol_variants ONLY when filepath exists (partial temp-dir safe)."""
    if not os.path.isfile(filepath):
        return
    _patch_eol_variants(eol_patch_fn, filepath, anchors, replacement, desc, superseded_marker=superseded_marker)


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    """Apply all Track A patches cleanly and idempotently against Telegram-Src."""
    # 1. AndroidManifest.xml: restore POST_NOTIFICATIONS, harden backup & permissions,
    #    and strip unused Play/Wear/Referral/Clipboard tracking surfaces.
    manifest = os.path.join(repo_path, "TMessagesProj", "src", "main", "AndroidManifest.xml")
    eol_patch_fn(
        manifest,
        "    <!-- stripped POST_NOTIFICATIONS for Colgram privacy -->",
        '    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />',
        "AndroidManifest.xml restore POST_NOTIFICATIONS",
    )
    _patch_eol_variants(
        eol_patch_fn,
        manifest,
        ['    <uses-permission android:name="android.permission.READ_CLIPBOARD"/>'],
        "    <!-- stripped clipboard permission for Colgram privacy -->",
        "AndroidManifest.xml strip READ_CLIPBOARD",
    )
    _skip_backup_strip = False
    if os.path.isfile(manifest):
        with open(manifest, "r", encoding="utf-8", errors="ignore") as _mf:
            _mtxt = _mf.read()
            _skip_backup_strip = 'android:allowBackup="false"' in _mtxt and 'android:dataExtractionRules=' in _mtxt
    if not _skip_backup_strip:
        _patch_eol_variants(
            eol_patch_fn,
            manifest,
            [
                """        android:allowBackup="true"
        android:hasFragileUserData="true"
        android:restoreAnyVersion="true"
        android:backupAgent=".BackupAgent\""""
            ],
            """        android:allowBackup="false"
        android:hasFragileUserData="true"
        android:restoreAnyVersion="false\"""",
            "AndroidManifest.xml disable allowBackup and strip BackupAgent",
        )
    _patch_eol_variants(
        eol_patch_fn,
        manifest,
        [
            """        <receiver
            android:name=".SmsReceiver"
            android:exported="true">
            <intent-filter>
                <action android:name="com.google.android.gms.auth.api.phone.SMS_RETRIEVED"/>
            </intent-filter>
        </receiver>""",
            """        <receiver
            android:name=".SmsReceiver"
            android:exported="true"
            android:permission="com.google.android.gms.auth.api.phone.permission.SEND">
            <intent-filter>
                <action android:name="com.google.android.gms.auth.api.phone.SMS_RETRIEVED"/>
            </intent-filter>
        </receiver>"""
        ],
        "        <!-- stripped sms retriever for Colgram privacy -->",
        "AndroidManifest.xml strip SmsReceiver",
    )
    _patch_eol_variants(
        eol_patch_fn,
        manifest,
        [
            """        <receiver android:name=".RefererReceiver" android:exported="true" android:permission="android.permission.INSTALL_PACKAGES">
            <intent-filter>
                <action android:name="com.android.vending.INSTALL_REFERRER" />
            </intent-filter>
        </receiver>"""
        ],
        "        <!-- stripped install referrer for Colgram privacy -->",
        "AndroidManifest.xml strip RefererReceiver",
    )
    _patch_eol_variants(
        eol_patch_fn,
        manifest,
        [
            """        <service
            android:name=".WearAuthListenerService"
            android:exported="true">
            <intent-filter>
                <action android:name="com.google.android.gms.wearable.MESSAGE_RECEIVED" />
                <data android:scheme="wear" android:host="*" android:pathPrefix="/tg-wear-auth/" />
            </intent-filter>
        </service>"""
        ],
        "        <!-- stripped wear auth listener for Colgram privacy -->",
        "AndroidManifest.xml strip WearAuthListenerService",
    )
    _patch_eol_variants(
        eol_patch_fn,
        manifest,
        ['        <meta-data android:name="com.google.android.gms.wallet.api.enabled" android:value="true" />'],
        "        <!-- stripped GMS wallet metadata for Colgram privacy -->",
        "AndroidManifest.xml strip GMS wallet metadata",
    )
    _patch_eol_variants(
        eol_patch_fn,
        manifest,
        ['        <meta-data android:name="com.google.android.gms.vision.DEPENDENCIES" android:value="face,barcode" />'],
        "        <!-- stripped GMS vision metadata for Colgram privacy -->",
        "AndroidManifest.xml strip GMS vision metadata",
    )
    _patch_eol_variants(
        eol_patch_fn,
        manifest,
        [
            """        <meta-data
            android:name="com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME"
            android:value="org.telegram.messenger.chromecast.ChromecastOptionsProvider" />"""
        ],
        "        <!-- stripped GMS cast metadata for Colgram privacy -->",
        "AndroidManifest.xml strip GMS cast metadata",
    )

    # 2. ApplicationLoader.java: start background services even when pushService pref is off,
    #    and diff NetworkCallback.onCapabilitiesChanged to ignore LTE RSSI / bandwidth jitter.
    app_loader = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "ApplicationLoader.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """    private static volatile  ConnectivityManager.NetworkCallback networkCallback;
    private static final Object colgramNetworkCallbackLock = new Object();
    private static volatile long colgramLastNetHandle = -1L;
    private static volatile int colgramLastNetMask = -1;
    private static volatile boolean colgramLastNetValidated = false;
    private static volatile long colgramLastCapRefreshMs = 0L;
    private static long lastNetworkCheckTypeTime;""",
            """    private static volatile  ConnectivityManager.NetworkCallback networkCallback;
    private static volatile long colgramLastNetHandle = -1L;
    private static volatile int colgramLastNetMask = -1;
    private static volatile boolean colgramLastNetValidated = false;
    private static volatile long colgramLastCapRefreshMs = 0L;
    private static long lastNetworkCheckTypeTime;""",
            """    private static volatile  ConnectivityManager.NetworkCallback networkCallback;
    private static long lastNetworkCheckTypeTime;""",
        ],
        """    private static volatile  ConnectivityManager.NetworkCallback networkCallback;
    private static final Object colgramNetworkCallbackLock = new Object();
    private static volatile long colgramLastNetHandle = -1L;
    private static volatile int colgramLastNetMask = -1;
    private static volatile boolean colgramLastNetValidated = false;
    private static volatile long colgramLastCapRefreshMs = 0L;
    // colgram-cg42-net-state-dedup
    private static volatile int colgramLastNotifiedOnline = -1;
    private static volatile int colgramLastNotifiedNetType = Integer.MIN_VALUE;
    private static volatile int colgramLastNotifiedSlow = -1;
    private static long lastNetworkCheckTypeTime;""",
        "ApplicationLoader.java network callback state fields, registration lock & notified-network tuple (CG41+CG42)",
        superseded_marker="// colgram-cg42-net-state-dedup",
    )
    # CG41: Gate premature startPushService() in onCreate until postInitApplication() initializes LocaleController/SharedConfig
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """        applicationHandler = new Handler(applicationContext.getMainLooper());

        AndroidUtilities.runOnUIThread(ApplicationLoader::startPushService);""",
        ],
        """        applicationHandler = new Handler(applicationContext.getMainLooper());

        // colgram-cg41-gate-start-push-until-inited
        AndroidUtilities.runOnUIThread(() -> {
            if (applicationInited) {
                startPushService();
            }
        });""",
        "ApplicationLoader.java gate cold-start startPushService until applicationInited (CG41)",
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """        ApplicationLoader app = (ApplicationLoader) ApplicationLoader.applicationContext;
        app.initPushServices();""",
        ],
        """        ApplicationLoader app = (ApplicationLoader) ApplicationLoader.applicationContext;
        app.initPushServices();
        // colgram-cg41-start-push-after-init
        AndroidUtilities.runOnUIThread(ApplicationLoader::startPushService);""",
        "ApplicationLoader.java trigger startPushService once postInitApplication completes (CG41)",
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """        // colgram-cg41-start-push-after-init
        AndroidUtilities.runOnUIThread(ApplicationLoader::startPushService);""",
        ],
        """        // colgram-cg41-start-push-after-init
        AndroidUtilities.runOnUIThread(ApplicationLoader::startPushService);
        // colgram-cg43-broadcast-postinit-scheduler
        AndroidUtilities.runOnUIThread(() -> {
            try {
                if (org.colgram.core.ColgramConfig.isBroadcasterEnabled()
                        && org.colgram.core.ColgramColemailerEngine.getInstance().hasActiveCampaigns()) {
                    org.telegram.messenger.ColgramNativeColemailerBridge.startScheduler();
                }
            } catch (Throwable ignored) {}
        });""",
        "ApplicationLoader.java auto-start broadcast scheduler in postInitApplication when active campaigns exist (CG43)",
        superseded_marker="// colgram-cg43-broadcast-postinit-scheduler",
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {
                    for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                        try {
                            if (UserConfig.getInstance(a).isClientActivated()) {
                                ConnectionsManager.getInstance(a).setPushConnectionEnabled(true);
                            }
                        } catch (Throwable ignored) {}
                    }""",
        ],
        """                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {
                    if (applicationInited) {
                        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                            try {
                                if (UserConfig.getInstance(a).isClientActivated()) {
                                    ConnectionsManager.getInstance(a).setPushConnectionEnabled(true);
                                }
                            } catch (Throwable ignored) {}
                        }
                    }""",
        "ApplicationLoader.java guard startPushService enabled branch ConnectionsManager init on applicationInited (CG41)",
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """        } else {
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {
                if (org.colgram.core.ColgramUiBridge.isAppInForeground()
                        || org.colgram.core.ColgramPowerGuard.isBatteryExemptionGranted(applicationContext)) {
                    try {
                        org.colgram.core.ColgramForegroundService.start(applicationContext);
                    } catch (Throwable ignored) {}
                }
                try {
                    org.colgram.core.ColgramForegroundService.scheduleDozeKeepalive(applicationContext);
                } catch (Throwable ignored) {}
                try {
                    org.colgram.core.ColgramBootJobService.scheduleProxyRefresh(applicationContext);
                } catch (Throwable ignored) {}
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    try {
                        if (UserConfig.getInstance(a).isClientActivated()) {
                            ConnectionsManager.getInstance(a).setPushConnectionEnabled(true);
                        }
                    } catch (Throwable ignored) {}
                }""",
            """        } else {
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    try {
                        if (UserConfig.getInstance(a).isClientActivated()) {
                            ConnectionsManager.getInstance(a).setPushConnectionEnabled(true);
                        }
                    } catch (Throwable ignored) {}
                }""",
        ],
        """        } else {
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {
                if (org.colgram.core.ColgramUiBridge.isAppInForeground()
                        || org.colgram.core.ColgramPowerGuard.isBatteryExemptionGranted(applicationContext)) {
                    try {
                        org.colgram.core.ColgramForegroundService.start(applicationContext);
                    } catch (Throwable ignored) {}
                }
                try {
                    org.colgram.core.ColgramForegroundService.scheduleDozeKeepalive(applicationContext);
                } catch (Throwable ignored) {}
                try {
                    org.colgram.core.ColgramBootJobService.scheduleProxyRefresh(applicationContext);
                } catch (Throwable ignored) {}
                if (applicationInited) {
                    for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                        try {
                            if (UserConfig.getInstance(a).isClientActivated()) {
                                ConnectionsManager.getInstance(a).setPushConnectionEnabled(true);
                            }
                        } catch (Throwable ignored) {}
                    }
                }""",
        "ApplicationLoader.java decouple always-background start from pushService pref & guard ConnectionsManager init",
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """        try {
            connectivityManager = (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            BroadcastReceiver networkStateReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    try {
                        currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
                    } catch (Throwable ignore) {

                    }

                    boolean isSlow = isConnectionSlow();
                    for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                        if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                            ConnectionsManager cm = ConnectionsManager.getInstance(a);
                            cm.checkConnection();
                            cm.resumeNetworkMaybe();
                            FileLoader.getInstance(a).onNetworkChanged(isSlow);
                        }
                    }
                }
            };
            IntentFilter filter = new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION);
            ApplicationLoader.applicationContext.registerReceiver(networkStateReceiver, filter);
        } catch (Exception e) {
            e.printStackTrace();
        }""",
        ],
        """        try {
            connectivityManager = (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                BroadcastReceiver networkStateReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        try {
                            currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
                        } catch (Throwable ignore) {

                        }

                        boolean isSlow = isConnectionSlow();
                        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                            if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                                ConnectionsManager cm = ConnectionsManager.getInstance(a);
                                cm.checkConnection();
                                cm.resumeNetworkMaybe();
                                FileLoader.getInstance(a).onNetworkChanged(isSlow);
                            }
                        }
                    }
                };
                IntentFilter filter = new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION);
                ApplicationLoader.applicationContext.registerReceiver(networkStateReceiver, filter);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }""",
        "ApplicationLoader.java gate legacy CONNECTIVITY_ACTION receiver below API 24",
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """                        networkCallback = new ConnectivityManager.NetworkCallback() {
                            @Override
                            public void onAvailable(@NonNull Network network) {
                                refreshNetworkAndNotify();
                            }

                            @Override
                            public void onLost(@NonNull Network network) {
                                refreshNetworkAndNotify();
                            }

                            @Override
                            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
                                refreshNetworkAndNotify();
                            }
                        };""",
            """                        networkCallback = new ConnectivityManager.NetworkCallback() {
                            private int colgramCapsMask(NetworkCapabilities caps) {
                                if (caps == null) return 0;
                                int mask = 0;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask |= 1;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask |= 2;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask |= 4;
                                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) mask |= 8;
                                return mask;
                            }

                            @Override
                            public void onAvailable(@NonNull Network network) {
                                colgramLastNetHandle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                NetworkCapabilities caps = null;
                                try {
                                    if (connectivityManager != null) {
                                        caps = connectivityManager.getNetworkCapabilities(network);
                                    }
                                } catch (Throwable ignored) {}
                                colgramLastNetMask = colgramCapsMask(caps);
                                colgramLastNetValidated = caps != null
                                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                refreshNetworkAndNotify();
                            }

                            @Override
                            public void onLost(@NonNull Network network) {
                                colgramLastNetHandle = -1L;
                                colgramLastNetMask = -1;
                                colgramLastNetValidated = false;
                                colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                refreshNetworkAndNotify();
                            }

                            @Override
                            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
                                long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                int mask = colgramCapsMask(networkCapabilities);
                                boolean validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                if (handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && validated == colgramLastNetValidated) {
                                    return;
                                }
                                long nowMs = android.os.SystemClock.elapsedRealtime();
                                if (handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && colgramLastCapRefreshMs > 0L
                                        && (nowMs - colgramLastCapRefreshMs) < 1500L) {
                                    return;
                                }
                                colgramLastNetHandle = handle;
                                colgramLastNetMask = mask;
                                colgramLastNetValidated = validated;
                                colgramLastCapRefreshMs = nowMs;
                                refreshNetworkAndNotify();
                            }
                        };""",
            "                        " + """networkCallback = new ConnectivityManager.NetworkCallback() {
                            private int colgramCapsMask(NetworkCapabilities caps) {
                                if (caps == null) return 0;
                                int mask = 0;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask |= 1;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask |= 2;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask |= 4;
                                return mask;
                            }

                            @Override
                            public void onAvailable(@NonNull Network network) {
                                colgramLastNetHandle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                NetworkCapabilities caps = null;
                                try {
                                    if (connectivityManager != null) {
                                        caps = connectivityManager.getNetworkCapabilities(network);
                                    }
                                } catch (Throwable ignored) {}
                                colgramLastNetMask = colgramCapsMask(caps);
                                colgramLastNetValidated = caps != null
                                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                refreshNetworkAndNotify();
                            }

                            @Override
                            public void onLost(@NonNull Network network) {
                                colgramLastNetHandle = -1L;
                                colgramLastNetMask = -1;
                                colgramLastNetValidated = false;
                                colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                refreshNetworkAndNotify();
                            }

                            @Override
                            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
                                long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                int mask = colgramCapsMask(networkCapabilities);
                                boolean validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                if (handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && validated == colgramLastNetValidated) {
                                    return;
                                }
                                boolean cellularOnly = (mask & 2) != 0 && (mask & 1) == 0 && (mask & 4) == 0;
                                if (handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && cellularOnly
                                        && !validated) {
                                    colgramLastNetValidated = false;
                                    return;
                                }
                                long nowMs = android.os.SystemClock.elapsedRealtime();
                                if (handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && colgramLastCapRefreshMs > 0L
                                        && (nowMs - colgramLastCapRefreshMs) < 1500L) {
                                    return;
                                }
                                colgramLastNetHandle = handle;
                                colgramLastNetMask = mask;
                                colgramLastNetValidated = validated;
                                colgramLastCapRefreshMs = nowMs;
                                refreshNetworkAndNotify();
                            }
                        };""",
            "                        " + """networkCallback = new ConnectivityManager.NetworkCallback() {
                            private int colgramCapsMask(NetworkCapabilities caps) {
                                if (caps == null) return 0;
                                int mask = 0;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask |= 1;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask |= 2;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask |= 4;
                                return mask;
                            }

                            @Override
                            public void onAvailable(@NonNull Network network) {
                                colgramLastNetHandle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                NetworkCapabilities caps = null;
                                try {
                                    if (connectivityManager != null) {
                                        caps = connectivityManager.getNetworkCapabilities(network);
                                    }
                                } catch (Throwable ignored) {}
                                colgramLastNetMask = colgramCapsMask(caps);
                                colgramLastNetValidated = caps != null
                                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                refreshNetworkAndNotify();
                            }

                            @Override
                            public void onLost(@NonNull Network network) {
                                long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                if (colgramLastNetHandle != -1L && handle != 0L && handle != colgramLastNetHandle) {
                                    return;
                                }
                                colgramLastNetHandle = -1L;
                                colgramLastNetMask = -1;
                                colgramLastNetValidated = false;
                                colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                refreshNetworkAndNotify();
                            }

                            @Override
                            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
                                long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                int mask = colgramCapsMask(networkCapabilities);
                                boolean validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                if (handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && validated == colgramLastNetValidated) {
                                    return;
                                }
                                boolean cellularOnly = (mask & 2) != 0 && (mask & 1) == 0 && (mask & 4) == 0;
                                if (handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && cellularOnly
                                        && !validated) {
                                    colgramLastNetValidated = false;
                                    return;
                                }
                                boolean validatedRecovered = !colgramLastNetValidated && validated;
                                long nowMs = android.os.SystemClock.elapsedRealtime();
                                if (handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && !validatedRecovered
                                        && colgramLastCapRefreshMs > 0L
                                        && (nowMs - colgramLastCapRefreshMs) < 1500L) {
                                    return;
                                }
                                colgramLastNetHandle = handle;
                                colgramLastNetMask = mask;
                                colgramLastNetValidated = validated;
                                colgramLastCapRefreshMs = nowMs;
                                refreshNetworkAndNotify();
                            }
                        };""",
            "                        " + """networkCallback = new ConnectivityManager.NetworkCallback() {
                            private int colgramCapsMask(NetworkCapabilities caps) {
                                if (caps == null) return 0;
                                int mask = 0;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask |= 1;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask |= 2;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask |= 4;
                                return mask;
                            }

                            @Override
                            public void onAvailable(@NonNull Network network) {
                                colgramLastNetHandle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                NetworkCapabilities caps = null;
                                try {
                                    if (connectivityManager != null) {
                                        caps = connectivityManager.getNetworkCapabilities(network);
                                    }
                                } catch (Throwable ignored) {}
                                int prevMask = colgramLastNetMask;
                                int nextMask = colgramCapsMask(caps);
                                boolean vpnChanged = prevMask != -1 && ((prevMask & 4) != (nextMask & 4));
                                colgramLastNetMask = nextMask;
                                colgramLastNetValidated = caps != null
                                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                colgramNotifySystemNetworkTransition(vpnChanged);
                                refreshNetworkAndNotify(vpnChanged);
                            }

                            @Override
                            public void onLost(@NonNull Network network) {
                                long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                boolean hadVpn = colgramLastNetMask != -1 && (colgramLastNetMask & 4) != 0;
                                if (colgramLastNetHandle != -1L && handle != 0L && handle != colgramLastNetHandle && !hadVpn) {
                                    return;
                                }
                                colgramLastNetHandle = -1L;
                                colgramLastNetMask = -1;
                                colgramLastNetValidated = false;
                                colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                colgramNotifySystemNetworkTransition(hadVpn);
                                refreshNetworkAndNotify(hadVpn);
                            }

                            @Override
                            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
                                long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                int mask = colgramCapsMask(networkCapabilities);
                                boolean vpnChanged = colgramLastNetMask != -1 && ((colgramLastNetMask & 4) != (mask & 4));
                                boolean validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                if (!vpnChanged
                                        && handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && validated == colgramLastNetValidated) {
                                    return;
                                }
                                boolean cellularOnly = (mask & 2) != 0 && (mask & 1) == 0 && (mask & 4) == 0;
                                if (!vpnChanged
                                        && handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && cellularOnly
                                        && !validated) {
                                    colgramLastNetValidated = false;
                                    return;
                                }
                                boolean validatedRecovered = !colgramLastNetValidated && validated;
                                long nowMs = android.os.SystemClock.elapsedRealtime();
                                if (!vpnChanged
                                        && handle == colgramLastNetHandle
                                        && mask == colgramLastNetMask
                                        && !validatedRecovered
                                        && colgramLastCapRefreshMs > 0L
                                        && (nowMs - colgramLastCapRefreshMs) < 1500L) {
                                    return;
                                }
                                colgramLastNetHandle = handle;
                                colgramLastNetMask = mask;
                                colgramLastNetValidated = validated;
                                colgramLastCapRefreshMs = nowMs;
                                colgramNotifySystemNetworkTransition(vpnChanged);
                                refreshNetworkAndNotify(vpnChanged);
                            }
                        };""",
            """                        networkCallback = new ConnectivityManager.NetworkCallback() {
                            private int colgramCapsMask(NetworkCapabilities caps) {
                                if (caps == null) return 0;
                                int mask = 0;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask |= 1;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask |= 2;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask |= 4;
                                return mask;
                            }

                            @Override
                            public void onAvailable(@NonNull Network network) {
                                try {
                                    colgramLastNetHandle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                    NetworkCapabilities caps = null;
                                    try {
                                        if (connectivityManager != null) {
                                            caps = connectivityManager.getNetworkCapabilities(network);
                                        }
                                    } catch (Throwable ignored) {}
                                    int prevMask = colgramLastNetMask;
                                    int nextMask = colgramCapsMask(caps);
                                    boolean vpnChanged = prevMask != -1 && ((prevMask & 4) != (nextMask & 4));
                                    colgramLastNetMask = nextMask;
                                    colgramLastNetValidated = caps != null
                                            && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                    colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                    colgramNotifySystemNetworkTransition(vpnChanged);
                                    refreshNetworkAndNotify(vpnChanged);
                                } catch (Throwable colgramCbErr) {
                                    FileLog.e(colgramCbErr);
                                }
                            }

                            @Override
                            public void onLost(@NonNull Network network) {
                                try {
                                    long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                    boolean hadVpn = colgramLastNetMask != -1 && (colgramLastNetMask & 4) != 0;
                                    if (colgramLastNetHandle != -1L && handle != 0L && handle != colgramLastNetHandle && !hadVpn) {
                                        return;
                                    }
                                    colgramLastNetHandle = -1L;
                                    colgramLastNetMask = -1;
                                    colgramLastNetValidated = false;
                                    colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                    colgramNotifySystemNetworkTransition(hadVpn);
                                    refreshNetworkAndNotify(hadVpn);
                                } catch (Throwable colgramCbErr) {
                                    FileLog.e(colgramCbErr);
                                }
                            }

                            @Override
                            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
                                try {
                                    long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                    int mask = colgramCapsMask(networkCapabilities);
                                    boolean vpnChanged = colgramLastNetMask != -1 && ((colgramLastNetMask & 4) != (mask & 4));
                                    boolean validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                    if (!vpnChanged
                                            && handle == colgramLastNetHandle
                                            && mask == colgramLastNetMask
                                            && validated == colgramLastNetValidated) {
                                        return;
                                    }
                                    boolean cellularOnly = (mask & 2) != 0 && (mask & 1) == 0 && (mask & 4) == 0;
                                    if (!vpnChanged
                                            && handle == colgramLastNetHandle
                                            && mask == colgramLastNetMask
                                            && cellularOnly
                                            && !validated) {
                                        colgramLastNetValidated = false;
                                        return;
                                    }
                                    boolean validatedRecovered = !colgramLastNetValidated && validated;
                                    long nowMs = android.os.SystemClock.elapsedRealtime();
                                    if (!vpnChanged
                                            && handle == colgramLastNetHandle
                                            && mask == colgramLastNetMask
                                            && !validatedRecovered
                                            && colgramLastCapRefreshMs > 0L
                                            && (nowMs - colgramLastCapRefreshMs) < 1500L) {
                                        return;
                                    }
                                    colgramLastNetHandle = handle;
                                    colgramLastNetMask = mask;
                                    colgramLastNetValidated = validated;
                                    colgramLastCapRefreshMs = nowMs;
                                    colgramNotifySystemNetworkTransition(vpnChanged);
                                    refreshNetworkAndNotify(vpnChanged);
                                } catch (Throwable colgramCbErr) {
                                    FileLog.e(colgramCbErr);
                                }
                            }
                        };""",
        ],
        """                        networkCallback = new ConnectivityManager.NetworkCallback() {
                            private int colgramCapsMask(NetworkCapabilities caps) {
                                if (caps == null) return 0;
                                int mask = 0;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask |= 1;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask |= 2;
                                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask |= 4;
                                return mask;
                            }

                            @Override
                            public void onAvailable(@NonNull Network network) {
                                try {
                                    // colgram-cg42-dedup-onavailable
                                    long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                    NetworkCapabilities caps = null;
                                    try {
                                        if (connectivityManager != null) {
                                            caps = connectivityManager.getNetworkCapabilities(network);
                                        }
                                    } catch (Throwable ignored) {}
                                    long prevHandle = colgramLastNetHandle;
                                    int prevMask = colgramLastNetMask;
                                    int nextMask = colgramCapsMask(caps);
                                    boolean nextValidated = caps != null
                                            && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                    long nowMs = android.os.SystemClock.elapsedRealtime();
                                    if (prevHandle != -1L && handle == prevHandle && nextMask == prevMask) {
                                        colgramLastNetValidated = nextValidated;
                                        return;
                                    }
                                    boolean initialCallback = (prevHandle == -1L && prevMask == -1);
                                    boolean vpnChanged = prevMask != -1 && ((prevMask & 4) != (nextMask & 4));
                                    colgramLastNetHandle = handle;
                                    colgramLastNetMask = nextMask;
                                    colgramLastNetValidated = nextValidated;
                                    colgramLastCapRefreshMs = nowMs;
                                    if (initialCallback
                                            && !colgramAnyActivatedAccountRawDisconnected()
                                            && colgramAllActivatedAccountsConnected()) {
                                        colgramSeedNotifiedNetworkTuple();
                                        return;
                                    }
                                    colgramInvalidateNotifiedNetworkTuple();
                                    colgramNotifySystemNetworkTransition(vpnChanged);
                                    refreshNetworkAndNotify(vpnChanged);
                                } catch (Throwable colgramCbErr) {
                                    FileLog.e(colgramCbErr);
                                }
                            }

                            @Override
                            public void onLost(@NonNull Network network) {
                                try {
                                    long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                    boolean hadVpn = colgramLastNetMask != -1 && (colgramLastNetMask & 4) != 0;
                                    if (colgramLastNetHandle != -1L && handle != 0L && handle != colgramLastNetHandle && !hadVpn) {
                                        return;
                                    }
                                    colgramLastNetHandle = -1L;
                                    colgramLastNetMask = -1;
                                    colgramLastNetValidated = false;
                                    colgramLastCapRefreshMs = android.os.SystemClock.elapsedRealtime();
                                    colgramInvalidateNotifiedNetworkTuple();
                                    colgramNotifySystemNetworkTransition(hadVpn);
                                    refreshNetworkAndNotify(hadVpn);
                                } catch (Throwable colgramCbErr) {
                                    FileLog.e(colgramCbErr);
                                }
                            }

                            @Override
                            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
                                try {
                                    long handle = Build.VERSION.SDK_INT >= 23 ? network.getNetworkHandle() : 0L;
                                    int mask = colgramCapsMask(networkCapabilities);
                                    boolean vpnChanged = colgramLastNetMask != -1 && ((colgramLastNetMask & 4) != (mask & 4));
                                    boolean validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                                    if (!vpnChanged
                                            && handle == colgramLastNetHandle
                                            && mask == colgramLastNetMask
                                            && validated == colgramLastNetValidated) {
                                        return;
                                    }
                                    boolean validatedRecovered = !colgramLastNetValidated && validated;
                                    // colgram-cg42-suppress-validated-flap
                                    if (!vpnChanged
                                            && handle == colgramLastNetHandle
                                            && mask == colgramLastNetMask) {
                                        colgramLastNetValidated = validated;
                                        if (!validatedRecovered || !colgramAnyActivatedAccountRawDisconnected()) {
                                            return;
                                        }
                                    }
                                    long nowMs = android.os.SystemClock.elapsedRealtime();
                                    if (!vpnChanged
                                            && handle == colgramLastNetHandle
                                            && mask == colgramLastNetMask
                                            && !validatedRecovered
                                            && colgramLastCapRefreshMs > 0L
                                            && (nowMs - colgramLastCapRefreshMs) < 1500L) {
                                        return;
                                    }
                                    colgramLastNetHandle = handle;
                                    colgramLastNetMask = mask;
                                    colgramLastNetValidated = validated;
                                    colgramLastCapRefreshMs = nowMs;
                                    colgramInvalidateNotifiedNetworkTuple();
                                    colgramNotifySystemNetworkTransition(vpnChanged);
                                    refreshNetworkAndNotify(vpnChanged);
                                } catch (Throwable colgramCbErr) {
                                    FileLog.e(colgramCbErr);
                                }
                            }
                        };""",
        "ApplicationLoader.java deduplicate onAvailable & suppress same-network VALIDATED flaps (CG41+CG42)",
        superseded_marker="// colgram-cg42-suppress-validated-flap",
    )
    eol_patch_fn(
        app_loader,
        """                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    if (networkCallback == null) {
                        networkCallback = new ConnectivityManager.NetworkCallback() {""",
        """                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    // colgram-cg41-sync-network-callback
                    synchronized (colgramNetworkCallbackLock) {
                    if (networkCallback == null) {
                        networkCallback = new ConnectivityManager.NetworkCallback() {""",
        "ApplicationLoader.java synchronize ensureCurrentNetworkGet callback registration start (CG41)",
    )
    eol_patch_fn(
        app_loader,
        """                        };
                        connectivityManager.registerDefaultNetworkCallback(networkCallback);
                    }
                }
            } catch (Throwable ignore) {""",
        """                        };
                        try {
                            connectivityManager.registerDefaultNetworkCallback(networkCallback);
                        } catch (Throwable colgramRegErr) {
                            networkCallback = null;
                            throw colgramRegErr;
                        }
                    }
                    }
                }
            } catch (Throwable ignore) {""",
        "ApplicationLoader.java synchronize ensureCurrentNetworkGet callback registration end (CG41)",
    )
    # Clean up if an earlier suffix-ordered run left the legacy CG24 colgramDeferredNetworkRefresh header above the CG25 block
    if os.path.exists(app_loader):
        with open(app_loader, "r", encoding="utf-8", errors="ignore") as _af:
            _al_txt = _af.read()
        _legacy_dup_hdr = """    private static final Runnable colgramDeferredNetworkRefresh = ApplicationLoader::refreshNetworkAndNotify;

    private static void colgramNotifySystemNetworkTransition(boolean isVpnTransition) {
        try {
            org.colgram.core.ColgramProxyManager.onSystemNetworkTransition(applicationContext, isVpnTransition);
        } catch (Throwable ignored) {}
    }

    private static void refreshNetworkAndNotify(boolean deferOnVpnTransition) {
        if (!deferOnVpnTransition) {
            refreshNetworkAndNotify();
            return;
        }
        lastKnownNetworkType = -1;
        lastNetworkCheckTypeTime = 0;
        try {
            if (connectivityManager != null) {
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
            }
        } catch (Throwable ignore) {
        }
        if (!applicationInited) {
            return;
        }
        boolean isSlow = isConnectionSlow();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    FileLoader.getInstance(a).onNetworkChanged(isSlow);
                }
            } catch (Throwable ignore) {
            }
        }
        if (applicationHandler != null) {
            applicationHandler.removeCallbacks(colgramDeferredNetworkRefresh);
            applicationHandler.postDelayed(colgramDeferredNetworkRefresh, 150L);
        } else {
            refreshNetworkAndNotify();
        }
    }

"""
        if "hasRecentForceReconnectWithin(650L)" in _al_txt and "ApplicationLoader::refreshNetworkAndNotify" in _al_txt:
            eol_patch_fn(app_loader, _legacy_dup_hdr, "", "ApplicationLoader.java strip duplicate legacy colgramDeferredNetworkRefresh")

    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """    private static final Runnable colgramDeferredNetworkRefresh = () -> {
        if (org.colgram.core.ColgramProxyManager.hasRecentForceReconnectWithin(650L)) {
            return;
        }
        refreshNetworkAndNotify();
    };

    private static void colgramNotifySystemNetworkTransition(boolean isVpnTransition) {
        try {
            org.colgram.core.ColgramProxyManager.onSystemNetworkTransition(applicationContext, isVpnTransition);
        } catch (Throwable ignored) {}
    }

    private static void refreshNetworkAndNotify(boolean deferOnVpnTransition) {
        boolean colgramOwnsCallback = false;
        try {
            colgramOwnsCallback = org.colgram.core.ColgramProxyManager.isNetworkCallbackRegistered();
        } catch (Throwable ignored) {}
        if (!deferOnVpnTransition && !colgramOwnsCallback) {
            refreshNetworkAndNotify();
            return;
        }
        lastKnownNetworkType = -1;
        lastNetworkCheckTypeTime = 0;
        try {
            if (connectivityManager != null) {
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
            }
        } catch (Throwable ignore) {
        }
        if (!applicationInited) {
            return;
        }
        boolean isSlow = isConnectionSlow();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    FileLoader.getInstance(a).onNetworkChanged(isSlow);
                }
            } catch (Throwable ignore) {
            }
        }
        if (applicationHandler != null) {
            applicationHandler.removeCallbacks(colgramDeferredNetworkRefresh);
            applicationHandler.postDelayed(colgramDeferredNetworkRefresh, 180L);
        } else if (!org.colgram.core.ColgramProxyManager.hasRecentForceReconnectWithin(650L)) {
            refreshNetworkAndNotify();
        }
    }

    private static void refreshNetworkAndNotify() {
        lastKnownNetworkType = -1;
        lastNetworkCheckTypeTime = 0;
        try {
            if (connectivityManager != null) {
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
            }
        } catch (Throwable ignore) {
        }
        if (!applicationInited) {
            return;
        }
        boolean isSlow = isConnectionSlow();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    ConnectionsManager cm = ConnectionsManager.getInstance(a);
                    cm.checkConnection();
                    cm.resumeNetworkMaybe();
                    FileLoader.getInstance(a).onNetworkChanged(isSlow);
                }
            } catch (Throwable ignore) {
            }
        }
    }""",
            """    private static final Runnable colgramDeferredNetworkRefresh = ApplicationLoader::refreshNetworkAndNotify;

    private static void colgramNotifySystemNetworkTransition(boolean isVpnTransition) {
        try {
            org.colgram.core.ColgramProxyManager.onSystemNetworkTransition(applicationContext, isVpnTransition);
        } catch (Throwable ignored) {}
    }

    private static void refreshNetworkAndNotify(boolean deferOnVpnTransition) {
        if (!deferOnVpnTransition) {
            refreshNetworkAndNotify();
            return;
        }
        lastKnownNetworkType = -1;
        lastNetworkCheckTypeTime = 0;
        try {
            if (connectivityManager != null) {
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
            }
        } catch (Throwable ignore) {
        }
        if (!applicationInited) {
            return;
        }
        boolean isSlow = isConnectionSlow();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    FileLoader.getInstance(a).onNetworkChanged(isSlow);
                }
            } catch (Throwable ignore) {
            }
        }
        if (applicationHandler != null) {
            applicationHandler.removeCallbacks(colgramDeferredNetworkRefresh);
            applicationHandler.postDelayed(colgramDeferredNetworkRefresh, 150L);
        } else {
            refreshNetworkAndNotify();
        }
    }

    private static void refreshNetworkAndNotify() {
        lastKnownNetworkType = -1;
        lastNetworkCheckTypeTime = 0;
        try {
            if (connectivityManager != null) {
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
            }
        } catch (Throwable ignore) {
        }
        if (!applicationInited) {
            return;
        }
        boolean isSlow = isConnectionSlow();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    ConnectionsManager cm = ConnectionsManager.getInstance(a);
                    cm.checkConnection();
                    cm.resumeNetworkMaybe();
                    FileLoader.getInstance(a).onNetworkChanged(isSlow);
                }
            } catch (Throwable ignore) {
            }
        }
    }""",
            """    private static void refreshNetworkAndNotify() {
        lastKnownNetworkType = -1;
        lastNetworkCheckTypeTime = 0;
        try {
            if (connectivityManager != null) {
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
            }
        } catch (Throwable ignore) {
        }
        if (!applicationInited) {
            return;
        }
        boolean isSlow = isConnectionSlow();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    ConnectionsManager cm = ConnectionsManager.getInstance(a);
                    cm.checkConnection();
                    cm.resumeNetworkMaybe();
                    FileLoader.getInstance(a).onNetworkChanged(isSlow);
                }
            } catch (Throwable ignore) {
            }
        }
    }"""
        ],
        """    private static void colgramInvalidateNotifiedNetworkTuple() {
        colgramLastNotifiedOnline = -1;
        colgramLastNotifiedNetType = Integer.MIN_VALUE;
        colgramLastNotifiedSlow = -1;
    }

    private static void colgramSeedNotifiedNetworkTuple() {
        try {
            colgramLastNotifiedOnline = isNetworkOnline() ? 1 : 0;
            colgramLastNotifiedNetType = getCurrentNetworkType();
            colgramLastNotifiedSlow = isConnectionSlow() ? 1 : 0;
        } catch (Throwable ignored) {}
    }

    private static boolean colgramAnyActivatedAccountRawDisconnected() {
        if (!applicationInited) {
            return false;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    if (ConnectionsManager.getInstance(a).colgramIsRawDisconnected()) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static boolean colgramAllActivatedAccountsConnected() {
        if (!applicationInited) {
            return false;
        }
        boolean found = false;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    found = true;
                    if (ConnectionsManager.getInstance(a).getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
                        return false;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return found;
    }

    private static boolean colgramShouldRefreshNetworkOnResume() {
        if (!applicationInited) {
            return false;
        }
        if (!colgramAllActivatedAccountsConnected()) {
            return true;
        }
        int onlineFlag = isNetworkOnline() ? 1 : 0;
        int netType = getCurrentNetworkType();
        int slowFlag = isConnectionSlow() ? 1 : 0;
        if (colgramLastNotifiedOnline == -1) {
            colgramLastNotifiedOnline = onlineFlag;
            colgramLastNotifiedNetType = netType;
            colgramLastNotifiedSlow = slowFlag;
            return false;
        }
        return colgramLastNotifiedOnline != onlineFlag
                || colgramLastNotifiedNetType != netType
                || colgramLastNotifiedSlow != slowFlag;
    }

    private static final Runnable colgramDeferredNetworkRefresh = () -> {
        if (org.colgram.core.ColgramProxyManager.hasRecentForceReconnectWithin(650L)) {
            return;
        }
        refreshNetworkAndNotify();
    };

    private static void colgramNotifySystemNetworkTransition(boolean isVpnTransition) {
        try {
            org.colgram.core.ColgramProxyManager.onSystemNetworkTransition(applicationContext, isVpnTransition);
        } catch (Throwable ignored) {}
    }

    private static void refreshNetworkAndNotify(boolean deferOnVpnTransition) {
        boolean colgramOwnsCallback = false;
        try {
            colgramOwnsCallback = org.colgram.core.ColgramProxyManager.isNetworkCallbackRegistered();
        } catch (Throwable ignored) {}
        if (!deferOnVpnTransition && !colgramOwnsCallback) {
            refreshNetworkAndNotify();
            return;
        }
        lastKnownNetworkType = -1;
        lastNetworkCheckTypeTime = 0;
        try {
            if (connectivityManager != null) {
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
            }
        } catch (Throwable ignore) {
        }
        if (!applicationInited) {
            return;
        }
        // colgram-cg42-no-dup-fileloader-notify
        if (applicationHandler != null) {
            applicationHandler.removeCallbacks(colgramDeferredNetworkRefresh);
            applicationHandler.postDelayed(colgramDeferredNetworkRefresh, 180L);
        } else if (!org.colgram.core.ColgramProxyManager.hasRecentForceReconnectWithin(650L)) {
            refreshNetworkAndNotify();
        }
    }

    private static void refreshNetworkAndNotify() {
        // colgram-cg42-zero-flap-refresh-network
        // colgram-cg64-bg-stagger-refresh-network
        lastKnownNetworkType = -1;
        lastNetworkCheckTypeTime = 0;
        try {
            if (connectivityManager != null) {
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
            }
        } catch (Throwable ignore) {
        }
        if (!applicationInited) {
            return;
        }
        boolean isOnline = isNetworkOnline();
        int netType = getCurrentNetworkType();
        boolean isSlow = isConnectionSlow();
        int onlineFlag = isOnline ? 1 : 0;
        int slowFlag = isSlow ? 1 : 0;
        boolean netUnchanged = colgramLastNotifiedOnline == onlineFlag
                && colgramLastNotifiedNetType == netType
                && colgramLastNotifiedSlow == slowFlag;
        colgramLastNotifiedOnline = onlineFlag;
        colgramLastNotifiedNetType = netType;
        colgramLastNotifiedSlow = slowFlag;
        boolean colgramBgPaused = mainInterfacePaused && !org.colgram.core.ColgramUiBridge.isAppInForeground();
        int colgramBgIdx = 0;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    final int accIdx = a;
                    final ConnectionsManager cm = ConnectionsManager.getInstance(accIdx);
                    if (colgramBgPaused) {
                        if ((!netUnchanged || cm.getConnectionState() != ConnectionsManager.ConnectionStateConnected)
                                && (cm.isPushConnectionEnabled() || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled())) {
                            final long staggerMs = colgramBgIdx * 1500L;
                            colgramBgIdx++;
                            if (staggerMs > 0L && applicationHandler != null) {
                                applicationHandler.postDelayed(() -> {
                                    try {
                                        cm.checkConnection();
                                    } catch (Throwable ignored) {}
                                }, staggerMs);
                            } else {
                                cm.checkConnection();
                            }
                        }
                        if (FileLoader.getInstance(accIdx).colgramHasActiveTransfers()) {
                            FileLoader.getInstance(accIdx).onNetworkChanged(isSlow);
                        }
                    } else {
                        if (!netUnchanged || cm.getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
                            cm.checkConnection();
                            cm.resumeNetworkMaybe();
                        }
                        FileLoader.getInstance(a).onNetworkChanged(isSlow);
                    }
                }
            } catch (Throwable ignore) {
            }
        }
    }""",
        "ApplicationLoader.java zero-flap refreshNetworkAndNotify & CG64 background stagger / idle FileLoader skip (CG42+CG64)",
        superseded_marker="// colgram-cg42-zero-flap-refresh-network",
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """    private static void refreshNetworkAndNotify() {
        // colgram-cg42-zero-flap-refresh-network
        lastKnownNetworkType = -1;
        lastNetworkCheckTypeTime = 0;
        try {
            if (connectivityManager != null) {
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
            }
        } catch (Throwable ignore) {
        }
        if (!applicationInited) {
            return;
        }
        boolean isOnline = isNetworkOnline();
        int netType = getCurrentNetworkType();
        boolean isSlow = isConnectionSlow();
        int onlineFlag = isOnline ? 1 : 0;
        int slowFlag = isSlow ? 1 : 0;
        boolean netUnchanged = colgramLastNotifiedOnline == onlineFlag
                && colgramLastNotifiedNetType == netType
                && colgramLastNotifiedSlow == slowFlag;
        colgramLastNotifiedOnline = onlineFlag;
        colgramLastNotifiedNetType = netType;
        colgramLastNotifiedSlow = slowFlag;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    ConnectionsManager cm = ConnectionsManager.getInstance(a);
                    if (!netUnchanged || cm.getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
                        cm.checkConnection();
                        cm.resumeNetworkMaybe();
                    }
                    FileLoader.getInstance(a).onNetworkChanged(isSlow);
                }
            } catch (Throwable ignore) {
            }
        }
    }""",
        ],
        """    private static void refreshNetworkAndNotify() {
        // colgram-cg42-zero-flap-refresh-network
        // colgram-cg64-bg-stagger-refresh-network
        lastKnownNetworkType = -1;
        lastNetworkCheckTypeTime = 0;
        try {
            if (connectivityManager != null) {
                currentNetworkInfo = connectivityManager.getActiveNetworkInfo();
            }
        } catch (Throwable ignore) {
        }
        if (!applicationInited) {
            return;
        }
        boolean isOnline = isNetworkOnline();
        int netType = getCurrentNetworkType();
        boolean isSlow = isConnectionSlow();
        int onlineFlag = isOnline ? 1 : 0;
        int slowFlag = isSlow ? 1 : 0;
        boolean netUnchanged = colgramLastNotifiedOnline == onlineFlag
                && colgramLastNotifiedNetType == netType
                && colgramLastNotifiedSlow == slowFlag;
        colgramLastNotifiedOnline = onlineFlag;
        colgramLastNotifiedNetType = netType;
        colgramLastNotifiedSlow = slowFlag;
        boolean colgramBgPaused = mainInterfacePaused && !org.colgram.core.ColgramUiBridge.isAppInForeground();
        int colgramBgIdx = 0;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                if (a == UserConfig.selectedAccount || UserConfig.getInstance(a).isClientActivated()) {
                    final int accIdx = a;
                    final ConnectionsManager cm = ConnectionsManager.getInstance(accIdx);
                    if (colgramBgPaused) {
                        if ((!netUnchanged || cm.getConnectionState() != ConnectionsManager.ConnectionStateConnected)
                                && (cm.isPushConnectionEnabled() || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled())) {
                            final long staggerMs = colgramBgIdx * 1500L;
                            colgramBgIdx++;
                            if (staggerMs > 0L && applicationHandler != null) {
                                applicationHandler.postDelayed(() -> {
                                    try {
                                        cm.checkConnection();
                                    } catch (Throwable ignored) {}
                                }, staggerMs);
                            } else {
                                cm.checkConnection();
                            }
                        }
                        if (FileLoader.getInstance(accIdx).colgramHasActiveTransfers()) {
                            FileLoader.getInstance(accIdx).onNetworkChanged(isSlow);
                        }
                    } else {
                        if (!netUnchanged || cm.getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
                            cm.checkConnection();
                            cm.resumeNetworkMaybe();
                        }
                        FileLoader.getInstance(a).onNetworkChanged(isSlow);
                    }
                }
            } catch (Throwable ignore) {
            }
        }
    }""",
        "ApplicationLoader.java upgrade refreshNetworkAndNotify to CG64 background stagger & idle FileLoader skip",
        superseded_marker="// colgram-cg64-bg-stagger-refresh-network",
    )
    file_loader_bg = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "FileLoader.java"
    )
    if os.path.isfile(file_loader_bg):
        _safe_patch_eol_variants(
            eol_patch_fn,
            file_loader_bg,
            [
                "    public void onNetworkChanged(final boolean slow) {",
            ],
            """    // colgram-cg64-has-active-transfers
    public boolean colgramHasActiveTransfers() {
        return !loadOperationPaths.isEmpty() || !uploadOperationPaths.isEmpty() || !uploadOperationPathsEnc.isEmpty();
    }

    public void onNetworkChanged(final boolean slow) {""",
            "FileLoader.java add colgramHasActiveTransfers fast-check (CG64)",
            superseded_marker="// colgram-cg64-has-active-transfers",
        )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """            NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> {
                if (id == NotificationCenter.screenStateChanged && isScreenOn
                        && (!mainInterfacePaused || org.colgram.core.ColgramUiBridge.isAppInForeground())) {
                    ensureCurrentNetworkGet(true);
                    refreshNetworkAndNotify();
                }
            }, NotificationCenter.screenStateChanged);""",
            """            NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> {
                if (id == NotificationCenter.screenStateChanged && isScreenOn) {
                    ensureCurrentNetworkGet(true);
                    refreshNetworkAndNotify();
                }
            }, NotificationCenter.screenStateChanged);""",
        ],
        """            NotificationCenter.getGlobalInstance().addObserver((id, account, args) -> {
                if (id == NotificationCenter.screenStateChanged && isScreenOn
                        && (!mainInterfacePaused || org.colgram.core.ColgramUiBridge.isAppInForeground())) {
                    // colgram-cg42-screen-on-skip-connected-refresh
                    ensureCurrentNetworkGet(true);
                    if (colgramShouldRefreshNetworkOnResume()) {
                        refreshNetworkAndNotify();
                    }
                }
            }, NotificationCenter.screenStateChanged);""",
        "ApplicationLoader.java gate screenStateChanged network refresh on foreground & network/state change (CG42)",
        superseded_marker="// colgram-cg42-screen-on-skip-connected-refresh",
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """                if (wasInBackground) {
                    ensureCurrentNetworkGet(true);
                    refreshNetworkAndNotify();
                    SimBindController.onAppForeground();
                }""",
            """                if (wasInBackground) {
                    ensureCurrentNetworkGet(true);
                    SimBindController.onAppForeground();
                    refreshNetworkAndNotify();
                }""",
            """                if (wasInBackground) {
                    ensureCurrentNetworkGet(true);
                    SimBindController.onAppForeground();
                }""",
        ],
        """                if (wasInBackground) {
                    // colgram-cg42-fg-skip-connected-refresh
                    ensureCurrentNetworkGet(true);
                    SimBindController.onAppForeground();
                    if (colgramShouldRefreshNetworkOnResume()) {
                        refreshNetworkAndNotify();
                    }
                }""",
        "ApplicationLoader.java skip redundant onActivityStarted refreshNetworkAndNotify when already connected on same network (CG42)",
        superseded_marker="// colgram-cg42-fg-skip-connected-refresh",
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            "            if (level >= TRIM_MEMORY_UI_HIDDEN || (!org.colgram.core.ColgramConfig.isUnlimitedMemoryEnabled() && level >= TRIM_MEMORY_RUNNING_MODERATE)) {",
            "            if (level >= TRIM_MEMORY_UI_HIDDEN || level >= TRIM_MEMORY_RUNNING_MODERATE) {",
        ],
        "            if (level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL) {",
        "ApplicationLoader.java clear ImageLoader memory only on RUNNING_CRITICAL / COMPLETE",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """            if (level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL) {
                ImageLoader.getInstance().clearMemory();""",
        ],
        """            // colgram-cg64-soft-trim-imageloader
            if (level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL) {
                ImageLoader.getInstance().clearMemory();""",
        "ApplicationLoader.java mark onTrimMemory for CG64 soft ImageLoader cache trim",
        superseded_marker="// colgram-cg64-soft-trim-imageloader",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """            // colgram-cg64-soft-trim-imageloader
            if (level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL) {""",
        ],
        """            // colgram-cg64-soft-trim-imageloader-v2
            if (level >= TRIM_MEMORY_BACKGROUND && level < TRIM_MEMORY_COMPLETE) {
                ImageLoader.getInstance().colgramSoftTrimMemory(25);
            } else if (level >= TRIM_MEMORY_UI_HIDDEN && level < TRIM_MEMORY_BACKGROUND) {
                ImageLoader.getInstance().colgramSoftTrimMemory(50);
            }
            if (level >= TRIM_MEMORY_COMPLETE || level == TRIM_MEMORY_RUNNING_CRITICAL) {""",
        "ApplicationLoader.java soft-trim ImageLoader caches to 50% on UI_HIDDEN and 25% on BACKGROUND (CG64)",
        superseded_marker="// colgram-cg64-soft-trim-imageloader-v2",
    )

    # 3. ConnectionsManager.java: expose colgramResetProxySignature(), volatile state fields,
    #    direct instant-send dispatch (excluding heavy media/upload RPCs), and non-blocking checkConnection offload.
    conn_mgr = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet", "ConnectionsManager.java"
    )
    if os.path.isfile(conn_mgr):
        with open(conn_mgr, "r", encoding="utf-8", errors="ignore") as _cm_f:
            _cm_raw = _cm_f.read()
        _dup_sig_re = re.compile(
            r'(public static String colgramGetLastProxySignature\(\)\s*\{\s*return colgramLastProxySignature;\s*\})'
            r'(\r?\n){2,}[ \t]*public static void colgramResetProxySignature\(\)\s*\{\s*colgramLastProxySignature = null;\s*\}'
        )
        _cm_dedup, _cm_dedup_n = _dup_sig_re.subn(r'\1', _cm_raw, count=1)
        if _cm_dedup_n > 0 and _cm_dedup != _cm_raw:
            with open(conn_mgr, "w", encoding="utf-8", newline="") as _cm_f:
                _cm_f.write(_cm_dedup)
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """    private static volatile String colgramLastProxySignature = null;

    public static void colgramResetProxySignature() {
        colgramLastProxySignature = null;
    }""",
            "    private static volatile String colgramLastProxySignature = null;",
        ],
        """    private static volatile String colgramLastProxySignature = null;

    public static void colgramResetProxySignature() {
        colgramLastProxySignature = null;
    }

    public static String colgramGetLastProxySignature() {
        return colgramLastProxySignature;
    }""",
        "ConnectionsManager.java add colgramResetProxySignature()",
    )
    eol_patch_fn(
        conn_mgr,
        """    private long lastPauseTime = System.currentTimeMillis();
    private boolean appPaused = true;
    private boolean isUpdating;
    private int connectionState;""",
        """    private volatile long lastPauseTime = System.currentTimeMillis();
    private volatile boolean appPaused = true;
    private volatile boolean isUpdating;
    private volatile int connectionState;""",
        "ConnectionsManager.java volatile state fields for direct instant send",
    )
    _cm_pre_norm = ""
    if os.path.exists(conn_mgr):
        with open(conn_mgr, "r", encoding="utf-8", errors="ignore") as _cm_pf:
            _cm_pre_norm = _cm_pf.read().replace("\r\n", "\n")
    # CG72: Always-run idempotent guard for ConnectionsManager.onProxyError() V2 hook
    # (runs even when consolidated_applied == True and upgrades obsolete reportProxyFailure/switchToNextProxy bodies).
    # Telegram 13.5.0+ removed C++ tgnet onProxyError() in favor of the Rust MTProto engine.
    if "public static void onProxyError()" in _cm_pre_norm:
        _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """    public static void onProxyError() {
        if (ColgramGuestProxyService.inProbeProcess()) return;
        // Colgram: the native layer reports a proxy connection failure here, which is the
        // only signal that actually travelled the whole proxy path. Record it against the
        // applied entry, then rotate immediately instead of waiting for the health check.
        try {
            org.colgram.core.ColgramProxyManager.reportProxyFailure();
        } catch (Throwable ignore) {

        }
        try {
            org.colgram.core.ColgramProxyManager.switchToNextProxy();
        } catch (Throwable ignore) {

        }
        // The stock alert is his to see only when the proxy was his choice. A transport the
        // bypass picked - and is already replacing - must not pop a dialog on top of the
        // rotation that is fixing it.
        AndroidUtilities.runOnUIThread(() -> {
            if (org.colgram.core.ColgramProxyManager.shouldShowProxyAlert()) {
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.needShowAlert, 3);
            }
        });
    }""",
            """    public static void onProxyError() {
        if (ColgramGuestProxyService.inProbeProcess()) return;
        // colgram-cg51-netpulse-v2-proxy-err
        // colgram-cg63-v2-local-only-proxy-err
        if (org.colgram.core.ColgramProxyManager.isV2LocalLoopbackRouteActive()) {
            try {
                org.colgram.core.net.MasqueH2Engine.onWakePulse();
            } catch (Throwable ignore) {

            }
            return;
        }
        // Colgram: the native layer reports a proxy connection failure here, which is the
        // only signal that actually travelled the whole proxy path. Record it against the
        // applied entry, then rotate immediately instead of waiting for the health check.
        try {
            org.colgram.core.ColgramProxyManager.reportProxyFailure();
        } catch (Throwable ignore) {

        }
        try {
            org.colgram.core.ColgramProxyManager.switchToNextProxy();
        } catch (Throwable ignore) {

        }
        // The stock alert is his to see only when the proxy was his choice. A transport the
        // bypass picked - and is already replacing - must not pop a dialog on top of the
        // rotation that is fixing it.
        AndroidUtilities.runOnUIThread(() -> {
            if (org.colgram.core.ColgramProxyManager.shouldShowProxyAlert()) {
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.needShowAlert, 3);
            }
        });
    }""",
            """    public static void onProxyError() {
        if (ColgramGuestProxyService.inProbeProcess()) return;
        // colgram-cg51-netpulse-v2-proxy-err
        if (org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()) {
            try {
                org.colgram.core.net.MasqueH2Engine.onWakePulse();
            } catch (Throwable ignore) {

            }
            return;
        }
        // Colgram: the native layer reports a proxy connection failure here, which is the
        // only signal that actually travelled the whole proxy path. Record it against the
        // applied entry, then rotate immediately instead of waiting for the health check.
        try {
            org.colgram.core.ColgramProxyManager.reportProxyFailure();
        } catch (Throwable ignore) {

        }
        try {
            org.colgram.core.ColgramProxyManager.switchToNextProxy();
        } catch (Throwable ignore) {

        }
        // The stock alert is his to see only when the proxy was his choice. A transport the
        // bypass picked - and is already replacing - must not pop a dialog on top of the
        // rotation that is fixing it.
        AndroidUtilities.runOnUIThread(() -> {
            if (org.colgram.core.ColgramProxyManager.shouldShowProxyAlert()) {
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.needShowAlert, 3);
            }
        });
    }""",
            """    public static void onProxyError() {
        // Colgram: the native layer reports a proxy connection failure here, which is the
        // only signal that actually travelled the whole proxy path. Record it against the
        // applied entry, then rotate immediately instead of waiting for the health check.
        try {
            org.colgram.core.ColgramProxyManager.reportProxyFailure();
        } catch (Throwable ignore) {

        }
        try {
            org.colgram.core.ColgramProxyManager.switchToNextProxy();
        } catch (Throwable ignore) {

        }
        // The stock alert is his to see only when the proxy was his choice. A transport the
        // bypass picked - and is already replacing - must not pop a dialog on top of the
        // rotation that is fixing it.
        AndroidUtilities.runOnUIThread(() -> {
            if (org.colgram.core.ColgramProxyManager.shouldShowProxyAlert()) {
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.needShowAlert, 3);
            }
        });
    }""",
            """    public static void onProxyError() {
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.needShowAlert, 3));
    }""",
        ],
        """    public static void onProxyError() {
        if (ColgramGuestProxyService.inProbeProcess()) return;
        // colgram-cg51-netpulse-v2-proxy-err
        // colgram-cg63-v2-local-only-proxy-err
        // colgram-cg647-v2-proxy-err-escalate
        if (org.colgram.core.ColgramProxyManager.isV2LocalLoopbackRouteActive()) {
            try {
                org.colgram.core.ColgramProxyManager.onV2LocalProxyError();
            } catch (Throwable ignore) {

            }
            return;
        }
        // Colgram: the native layer reports a proxy connection failure here, which is the
        // only signal that actually travelled the whole proxy path. Record it against the
        // applied entry, then rotate immediately instead of waiting for the health check.
        try {
            org.colgram.core.ColgramProxyManager.reportProxyFailure();
        } catch (Throwable ignore) {

        }
        try {
            org.colgram.core.ColgramProxyManager.switchToNextProxy();
        } catch (Throwable ignore) {

        }
        // The stock alert is his to see only when the proxy was his choice. A transport the
        // bypass picked - and is already replacing - must not pop a dialog on top of the
        // rotation that is fixing it.
        AndroidUtilities.runOnUIThread(() -> {
            if (org.colgram.core.ColgramProxyManager.shouldShowProxyAlert()) {
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.needShowAlert, 3);
            }
        });
    }""",
            "ConnectionsManager.java onProxyError V2 local-only escalation hook (CG64.7/CG72)",
            superseded_marker="// colgram-cg647-v2-proxy-err-escalate",
        )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """    private static boolean colgramIsInstantSendRequest(TLObject object) {
        return colgramIsOnlineTriggeringRequest(object)
                || object instanceof TLRPC.TL_messages_addPollAnswer
                || object instanceof TLRPC.TL_messages_deletePollAnswer
                || object instanceof TLRPC.TL_messages_toggleTodoCompleted
                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer
                || object instanceof TLRPC.TL_messages_uploadMedia;
    }""",
        ],
        """    private static boolean colgramIsInstantSendRequest(TLObject object) {
        return object instanceof TLRPC.TL_messages_sendMessage
                || object instanceof TLRPC.TL_messages_forwardMessages
                || object instanceof TLRPC.TL_messages_editMessage
                || object instanceof TLRPC.TL_messages_sendReaction
                || object instanceof TLRPC.TL_messages_sendInlineBotResult
                || object instanceof TLRPC.TL_messages_sendVote
                || object instanceof TLRPC.TL_messages_addPollAnswer
                || object instanceof TLRPC.TL_messages_deletePollAnswer
                || object instanceof TLRPC.TL_messages_toggleTodoCompleted
                || object instanceof TLRPC.TL_messages_getBotCallbackAnswer;
    }""",
        "ConnectionsManager.java remove heavy media and upload RPCs from colgramIsInstantSendRequest",
        superseded_marker=(
            "|| object instanceof TLRPC.TL_messages_readEncryptedHistory",
            "// colgram-cg42-fifo-read-rpcs",
            "// colgram-cg43-instant-send-media",
        ),
    )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """    public int sendRequestSync(final TLObject object, final RequestDelegate onComplete, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        sendRequestInternal(object, onComplete, null, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
        return requestToken;
    }

    private static boolean colgramIsDirectSendResponseSafe(TLObject object) {
        if (object instanceof TLRPC.TL_messages_sendMedia) {
            return !(((TLRPC.TL_messages_sendMedia) object).media instanceof TLRPC.TL_inputMediaGame);
        }
        return object instanceof TLRPC.TL_messages_sendMessage
                || object instanceof TLRPC.TL_messages_sendMultiMedia;
    }

    public int sendRequest(final TLObject object, final RequestDelegate onComplete, final RequestDelegateTimestamp onCompleteTimestamp, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        if (!ColgramGuestProxyService.inProbeProcess() && colgramIsInstantSendRequest(object)) {
            sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
            return requestToken;
        }
        final boolean colgramAllowSpamMentionClear = org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear();
        Utilities.stageQueue.postRunnable(() -> {
            if (colgramAllowSpamMentionClear) {
                org.colgram.core.ColgramGhostMode.runAllowingSpamMentionClear(() ->
                        sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken));
            } else {
                sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
            }
        });
        return requestToken;
    }""",
            """    public int sendRequestSync(final TLObject object, final RequestDelegate onComplete, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        sendRequestInternal(object, onComplete, null, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
        return requestToken;
    }

    private static boolean colgramIsDirectSendResponseSafe(TLObject object) {
        return object instanceof TLRPC.TL_messages_sendMessage
                || object instanceof TLRPC.TL_messages_sendMedia
                || object instanceof TLRPC.TL_messages_sendMultiMedia;
    }

    public int sendRequest(final TLObject object, final RequestDelegate onComplete, final RequestDelegateTimestamp onCompleteTimestamp, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        if (!ColgramGuestProxyService.inProbeProcess() && colgramIsInstantSendRequest(object)) {
            sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
            return requestToken;
        }
        Utilities.stageQueue.postRunnable(() -> {
            sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
        });
        return requestToken;
    }""",
            """    public int sendRequestSync(final TLObject object, final RequestDelegate onComplete, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        sendRequestInternal(object, onComplete, null, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
        return requestToken;
    }

    private static boolean colgramIsDirectSendResponseSafe(TLObject object) {
        if (object instanceof TLRPC.TL_messages_sendMedia) {
            return !(((TLRPC.TL_messages_sendMedia) object).media instanceof TLRPC.TL_inputMediaGame);
        }
        return object instanceof TLRPC.TL_messages_sendMessage
                || object instanceof TLRPC.TL_messages_sendMultiMedia;
    }

    public int sendRequest(final TLObject object, final RequestDelegate onComplete, final RequestDelegateTimestamp onCompleteTimestamp, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        if (!ColgramGuestProxyService.inProbeProcess() && colgramIsInstantSendRequest(object)) {
            sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
            return requestToken;
        }
        Utilities.stageQueue.postRunnable(() -> {
            sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
        });
        return requestToken;
    }""",
            """    public int sendRequestSync(final TLObject object, final RequestDelegate onComplete, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        sendRequestInternal(object, onComplete, null, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
        return requestToken;
    }

    public int sendRequest(final TLObject object, final RequestDelegate onComplete, final RequestDelegateTimestamp onCompleteTimestamp, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        Utilities.stageQueue.postRunnable(() -> {
            sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
        });
        return requestToken;
    }""",
            """    public int sendRequestSync(final TLMethod<?> object, final RequestDelegate onComplete, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        sendRequestInternal(object, onComplete, null, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
        return requestToken;
    }

    public int sendRequest(final TLMethod<?> object, final RequestDelegate onComplete, final RequestDelegateTimestamp onCompleteTimestamp, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        Utilities.stageQueue.postRunnable(() -> {
            sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
        });
        return requestToken;
    }""",
        ],
        """    public int sendRequestSync(final TLMethod<?> object, final RequestDelegate onComplete, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        sendRequestInternal(object, onComplete, null, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
        return requestToken;
    }

    public int sendRequest(final TLMethod<?> object, final RequestDelegate onComplete, final RequestDelegateTimestamp onCompleteTimestamp, final QuickAckDelegate onQuickAck, final WriteToSocketDelegate onWriteToSocket, final int flags, final int datacenterId, final int connectionType, final boolean immediate) {
        final int requestToken = lastRequestToken.getAndIncrement();
        if (!ColgramGuestProxyService.inProbeProcess() && colgramIsInstantSendRequest(object)) {
            sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
            return requestToken;
        }
        final boolean colgramAllowSpamMentionClear = org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear();
        Utilities.stageQueue.postRunnable(() -> {
            if (colgramAllowSpamMentionClear) {
                org.colgram.core.ColgramGhostMode.runAllowingSpamMentionClear(() ->
                        sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken));
            } else {
                sendRequestInternal(object, onComplete, onCompleteTimestamp, onQuickAck, onWriteToSocket, flags, datacenterId, connectionType, immediate, requestToken);
            }
        });
        return requestToken;
    }""",
        "ConnectionsManager.java strip colgramIsDirectSendResponseSafe, bypass stageQueue on instant text sends, and propagate Contract A read exemption",
    )
    if os.path.isfile(conn_mgr):
        with open(conn_mgr, "r", encoding="utf-8", errors="ignore") as _cm_f:
            _cm_txt = _cm_f.read()
        if "colgramShouldDropFirewallRequest" in _cm_txt:
            eol_patch_fn(
                conn_mgr,
                """    private static TLObject colgramSyntheticFirewallResponse(TLObject object) {
        if (object instanceof TLRPC.TL_messages_getSponsoredMessages) {
            return new TLRPC.TL_messages_sponsoredMessages();
        }
        if (object instanceof TLRPC.TL_messages_readHistory
                || object instanceof TLRPC.TL_messages_readMessageContents
                || object instanceof TLRPC.TL_channels_readMessageContents) {
            return new TLRPC.TL_messages_affectedMessages();
        }
        if (object instanceof TLRPC.TL_channels_readHistory
                || object instanceof TLRPC.TL_messages_readSavedHistory
                || object instanceof TLRPC.TL_messages_readMentions
                || object instanceof TLRPC.TL_messages_readReactions) {
            return new TLRPC.TL_messages_affectedHistory();
        }
        return new TLRPC.TL_boolTrue();
    }""",
                """    private static TLObject colgramSyntheticFirewallResponse(TLObject object) {
        if (object instanceof TLRPC.TL_messages_getSponsoredMessages) {
            return new TLRPC.TL_messages_sponsoredMessages();
        }
        if (object instanceof TLRPC.TL_contacts_getSponsoredPeers) {
            return new TLRPC.TL_contacts_sponsoredPeersEmpty();
        }
        if (object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_readStories) {
            return new org.telegram.tgnet.Vector<>(org.telegram.tgnet.Vector.Int::TLDeserialize);
        }
        if (object instanceof TLRPC.TL_messages_readPollVotes
                || object instanceof TLRPC.TL_messages_readMentions
                || object instanceof TLRPC.TL_messages_readReactions) {
            return new TLRPC.TL_messages_affectedHistory();
        }
        if (object instanceof TLRPC.TL_messages_readHistory
                || object instanceof TLRPC.TL_messages_readMessageContents) {
            return new TLRPC.TL_messages_affectedMessages();
        }
        if (object instanceof TLRPC.TL_channels_readHistory
                || object instanceof TLRPC.TL_messages_readSavedHistory
                || object instanceof TLRPC.TL_channels_readMessageContents) {
            return new TLRPC.TL_boolTrue();
        }
        return new TLRPC.TL_boolTrue();
    }""",
                "ConnectionsManager.java fix synthetic firewall TL response types",
            )
        if "colgramShouldDropFirewallRequest" in _cm_txt and "if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {" not in _cm_txt:
            _patch_eol_variants(
                eol_patch_fn,
                conn_mgr,
                [
                    """        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()
                && !org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()) {
            if (object instanceof TLRPC.TL_messages_readHistory
                    || object instanceof TLRPC.TL_channels_readHistory
                    || object instanceof TLRPC.TL_messages_readDiscussion
                    || object instanceof TLRPC.TL_messages_readSavedHistory
                    || object instanceof TLRPC.TL_messages_readMessageContents
                    || object instanceof TLRPC.TL_channels_readMessageContents
                    || object instanceof TLRPC.TL_messages_readMentions
                    || object instanceof TLRPC.TL_messages_readReactions
                    || object instanceof TLRPC.TL_messages_readPollVotes
                    || object instanceof TLRPC.TL_messages_readEncryptedHistory) {
                return true;
            }
        }""",
                    """        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()
                && !org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()) {
            if (object instanceof TLRPC.TL_messages_readHistory
                    || object instanceof TLRPC.TL_channels_readHistory
                    || object instanceof TLRPC.TL_messages_readSavedHistory
                    || object instanceof TLRPC.TL_messages_readMessageContents
                    || object instanceof TLRPC.TL_channels_readMessageContents
                    || object instanceof TLRPC.TL_messages_readMentions
                    || object instanceof TLRPC.TL_messages_readReactions
                    || object instanceof TLRPC.TL_messages_readPollVotes) {
                return true;
            }
        }""",
                ],
                """        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {
            if (object instanceof TLRPC.TL_messages_readHistory
                    || object instanceof TLRPC.TL_channels_readHistory
                    || object instanceof TLRPC.TL_messages_readDiscussion
                    || object instanceof TLRPC.TL_messages_readSavedHistory
                    || object instanceof TLRPC.TL_messages_readReactions
                    || object instanceof TLRPC.TL_messages_readPollVotes
                    || object instanceof TLRPC.TL_messages_readEncryptedHistory) {
                return true;
            }
            if (!org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()
                    && (object instanceof TLRPC.TL_messages_readMentions
                            || object instanceof TLRPC.TL_messages_readMessageContents
                            || object instanceof TLRPC.TL_channels_readMessageContents)) {
                return true;
            }
        }""",
                "ConnectionsManager.java allow spam mention clear for readMentions and readMessageContents",
            )
        if "colgramShouldDropFirewallRequest" in _cm_txt:
            _patch_eol_variants(
                eol_patch_fn,
                conn_mgr,
                [
                    """        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {
            if (object instanceof TLRPC.TL_messages_readHistory
                    || object instanceof TLRPC.TL_channels_readHistory
                    || object instanceof TLRPC.TL_messages_readDiscussion
                    || object instanceof TLRPC.TL_messages_readSavedHistory
                    || object instanceof TLRPC.TL_messages_readMentions
                    || object instanceof TLRPC.TL_messages_readReactions
                    || object instanceof TLRPC.TL_messages_readPollVotes
                    || object instanceof TLRPC.TL_messages_readEncryptedHistory) {
                return true;
            }
            if (!org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()
                    && (object instanceof TLRPC.TL_messages_readMessageContents
                            || object instanceof TLRPC.TL_channels_readMessageContents)) {
                return true;
            }
        }""",
                ],
                """        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {
            if (object instanceof TLRPC.TL_messages_readHistory
                    || object instanceof TLRPC.TL_channels_readHistory
                    || object instanceof TLRPC.TL_messages_readDiscussion
                    || object instanceof TLRPC.TL_messages_readSavedHistory
                    || object instanceof TLRPC.TL_messages_readReactions
                    || object instanceof TLRPC.TL_messages_readPollVotes
                    || object instanceof TLRPC.TL_messages_readEncryptedHistory) {
                return true;
            }
            if (!org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()
                    && (object instanceof TLRPC.TL_messages_readMentions
                            || object instanceof TLRPC.TL_messages_readMessageContents
                            || object instanceof TLRPC.TL_channels_readMessageContents)) {
                return true;
            }
        }""",
                "ConnectionsManager.java exempt TL_messages_readMentions during explicit spam mention clear (CG65 P0-1)",
                superseded_marker="&& (object instanceof TLRPC.TL_messages_readMentions",
            )
    _cm_norm = ""
    if os.path.exists(conn_mgr):
        with open(conn_mgr, "r", encoding="utf-8", errors="ignore") as f:
            _cm_norm = f.read().replace("\r\n", "\n")
    if "private static boolean colgramShouldDropFirewallRequest" not in _cm_norm:
        _patch_eol_variants(
            eol_patch_fn,
            conn_mgr,
            [
                """    private void sendRequestInternal(TLObject object, RequestDelegate onComplete, RequestDelegateTimestamp onCompleteTimestamp, QuickAckDelegate onQuickAck, WriteToSocketDelegate onWriteToSocket, int flags, int datacenterId, int connectionType, boolean immediate, int requestToken) {
        if (object instanceof org.telegram.tgnet.tl.TL_account.updateStatus""",
                """    private void sendRequestInternal(TLMethod<?> object, RequestDelegate onComplete, RequestDelegateTimestamp onCompleteTimestamp, QuickAckDelegate onQuickAck, WriteToSocketDelegate onWriteToSocket, int flags, int datacenterId, int connectionType, boolean immediate, int requestToken) {
        if (object instanceof TLMethod_account_updateStatus""",
            ],
            """    private static boolean colgramShouldDropFirewallRequest(TLObject object) {
        if (object == null) return false;
        if (object instanceof TLRPC.TL_help_saveAppLog
                || object instanceof TLRPC.TL_messages_viewSponsoredMessage) {
            return true;
        }
        if (object instanceof org.telegram.tgnet.tl.TL_account.updateDeviceLocked
                && org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            return true;
        }
        if ((object instanceof TLRPC.TL_messages_getSponsoredMessages
                || object instanceof TLRPC.TL_contacts_getSponsoredPeers)
                && org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {
            return true;
        }
        if (org.colgram.core.ColgramConfig.isGhostTypingEnabled()
                && object instanceof TLRPC.TL_messages_setTyping) {
            return true;
        }
        if (org.colgram.core.ColgramConfig.isStealthStoriesEnabled()
                && object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_readStories) {
            return true;
        }
        if (org.colgram.core.ColgramConfig.isHideScreenshotNotifyEnabled()
                && object instanceof TLRPC.TL_messages_sendScreenshotNotification) {
            return true;
        }
        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {
            if (object instanceof TLRPC.TL_messages_readHistory
                    || object instanceof TLRPC.TL_channels_readHistory
                    || object instanceof TLRPC.TL_messages_readDiscussion
                    || object instanceof TLRPC.TL_messages_readSavedHistory
                    || object instanceof TLRPC.TL_messages_readReactions
                    || object instanceof TLRPC.TL_messages_readPollVotes
                    || object instanceof TLRPC.TL_messages_readEncryptedHistory) {
                return true;
            }
            if (!org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()
                    && (object instanceof TLRPC.TL_messages_readMentions
                            || object instanceof TLRPC.TL_messages_readMessageContents
                            || object instanceof TLRPC.TL_channels_readMessageContents)) {
                return true;
            }
        }
        return false;
    }

    private static TLObject colgramSyntheticFirewallResponse(TLObject object) {
        if (object instanceof TLRPC.TL_messages_getSponsoredMessages) {
            return new TLRPC.TL_messages_sponsoredMessages();
        }
        if (object instanceof TLRPC.TL_contacts_getSponsoredPeers) {
            return new TLRPC.TL_contacts_sponsoredPeersEmpty();
        }
        if (object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_readStories) {
            return new org.telegram.tgnet.Vector<>(org.telegram.tgnet.Vector.Int::TLDeserialize);
        }
        if (object instanceof TLRPC.TL_messages_readPollVotes
                || object instanceof TLRPC.TL_messages_readMentions
                || object instanceof TLRPC.TL_messages_readReactions) {
            return new TLRPC.TL_messages_affectedHistory();
        }
        if (object instanceof TLRPC.TL_messages_readHistory
                || object instanceof TLRPC.TL_messages_readMessageContents) {
            return new TLRPC.TL_messages_affectedMessages();
        }
        if (object instanceof TLRPC.TL_channels_readHistory
                || object instanceof TLRPC.TL_messages_readSavedHistory
                || object instanceof TLRPC.TL_channels_readMessageContents) {
            return new TLRPC.TL_boolTrue();
        }
        return new TLRPC.TL_boolTrue();
    }

    private void sendRequestInternal(TLMethod<?> object, RequestDelegate onComplete, RequestDelegateTimestamp onCompleteTimestamp, QuickAckDelegate onQuickAck, WriteToSocketDelegate onWriteToSocket, int flags, int datacenterId, int connectionType, boolean immediate, int requestToken) {
        if (object instanceof TLRPC.TL_messages_getMessagesViews
                && org.colgram.core.ColgramConfig.isGhostReadEnabled()) {
            ((TLRPC.TL_messages_getMessagesViews) object).increment = false;
        }
        if (colgramShouldDropFirewallRequest(object)) {
            final TLObject syntheticResp = colgramSyntheticFirewallResponse(object);
            object.freeResources();
            if (onComplete != null || onCompleteTimestamp != null) {
                Utilities.stageQueue.postRunnable(() -> {
                    if (onComplete != null) {
                        onComplete.run(syntheticResp, null);
                    } else if (onCompleteTimestamp != null) {
                        onCompleteTimestamp.run(syntheticResp, null, 0L);
                    }
                });
            }
            return;
        }
        if (object instanceof TLMethod_account_updateStatus""" if "private void sendRequestInternal(TLMethod<?> object," in _cm_norm else """    private static boolean colgramShouldDropFirewallRequest(TLObject object) {
        if (object == null) return false;
        if (object instanceof TLRPC.TL_help_saveAppLog
                || object instanceof TLRPC.TL_messages_viewSponsoredMessage) {
            return true;
        }
        if (object instanceof org.telegram.tgnet.tl.TL_account.updateDeviceLocked
                && org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            return true;
        }
        if ((object instanceof TLRPC.TL_messages_getSponsoredMessages
                || object instanceof TLRPC.TL_contacts_getSponsoredPeers)
                && org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {
            return true;
        }
        if (org.colgram.core.ColgramConfig.isGhostTypingEnabled()
                && object instanceof TLRPC.TL_messages_setTyping) {
            return true;
        }
        if (org.colgram.core.ColgramConfig.isStealthStoriesEnabled()
                && object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_readStories) {
            return true;
        }
        if (org.colgram.core.ColgramConfig.isHideScreenshotNotifyEnabled()
                && object instanceof TLRPC.TL_messages_sendScreenshotNotification) {
            return true;
        }
        if (org.colgram.core.ColgramConfig.isGhostReadEnabled()) {
            if (object instanceof TLRPC.TL_messages_readHistory
                    || object instanceof TLRPC.TL_channels_readHistory
                    || object instanceof TLRPC.TL_messages_readDiscussion
                    || object instanceof TLRPC.TL_messages_readSavedHistory
                    || object instanceof TLRPC.TL_messages_readReactions
                    || object instanceof TLRPC.TL_messages_readPollVotes
                    || object instanceof TLRPC.TL_messages_readEncryptedHistory) {
                return true;
            }
            if (!org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()
                    && (object instanceof TLRPC.TL_messages_readMentions
                            || object instanceof TLRPC.TL_messages_readMessageContents
                            || object instanceof TLRPC.TL_channels_readMessageContents)) {
                return true;
            }
        }
        return false;
    }

    private static TLObject colgramSyntheticFirewallResponse(TLObject object) {
        if (object instanceof TLRPC.TL_messages_getSponsoredMessages) {
            return new TLRPC.TL_messages_sponsoredMessages();
        }
        if (object instanceof TLRPC.TL_contacts_getSponsoredPeers) {
            return new TLRPC.TL_contacts_sponsoredPeersEmpty();
        }
        if (object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_readStories) {
            return new org.telegram.tgnet.Vector<>(org.telegram.tgnet.Vector.Int::TLDeserialize);
        }
        if (object instanceof TLRPC.TL_messages_readPollVotes
                || object instanceof TLRPC.TL_messages_readMentions
                || object instanceof TLRPC.TL_messages_readReactions) {
            return new TLRPC.TL_messages_affectedHistory();
        }
        if (object instanceof TLRPC.TL_messages_readHistory
                || object instanceof TLRPC.TL_messages_readMessageContents) {
            return new TLRPC.TL_messages_affectedMessages();
        }
        if (object instanceof TLRPC.TL_channels_readHistory
                || object instanceof TLRPC.TL_messages_readSavedHistory
                || object instanceof TLRPC.TL_channels_readMessageContents) {
            return new TLRPC.TL_boolTrue();
        }
        return new TLRPC.TL_boolTrue();
    }

    private void sendRequestInternal(TLObject object, RequestDelegate onComplete, RequestDelegateTimestamp onCompleteTimestamp, QuickAckDelegate onQuickAck, WriteToSocketDelegate onWriteToSocket, int flags, int datacenterId, int connectionType, boolean immediate, int requestToken) {
        if (object instanceof TLRPC.TL_messages_getMessagesViews
                && org.colgram.core.ColgramConfig.isGhostReadEnabled()) {
            ((TLRPC.TL_messages_getMessagesViews) object).increment = false;
        }
        if (colgramShouldDropFirewallRequest(object)) {
            final TLObject syntheticResp = colgramSyntheticFirewallResponse(object);
            object.freeResources();
            if (onComplete != null || onCompleteTimestamp != null) {
                Utilities.stageQueue.postRunnable(() -> {
                    if (onComplete != null) {
                        onComplete.run(syntheticResp, null);
                    } else if (onCompleteTimestamp != null) {
                        onCompleteTimestamp.run(syntheticResp, null, 0L);
                    }
                });
            }
            return;
        }
        if (object instanceof org.telegram.tgnet.tl.TL_account.updateStatus""",
            "ConnectionsManager.java centralized MTProto privacy and telemetry firewall",
        )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """        if (object instanceof org.telegram.tgnet.tl.TL_account.updateDeviceLocked
                && (org.colgram.core.ColgramConfig.isCloakEnabled()
                        || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled())) {
            return true;
        }"""
        ],
        """        if (object instanceof org.telegram.tgnet.tl.TL_account.updateDeviceLocked
                && org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            return true;
        }""",
        "ConnectionsManager.java gate updateDeviceLocked drop strictly on max-anonymity",
        superseded_marker="// colgram-cg68-fw-ghost-online-drops",
    )
    _conn_mgr_norm = ""
    if os.path.exists(conn_mgr):
        with open(conn_mgr, "r", encoding="utf-8", errors="ignore") as _cm_f:
            _conn_mgr_norm = _cm_f.read().replace("\r\n", "\n")
    _conn_has_eff_push = "        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();" in _conn_mgr_norm
    _conn_rust_guard_line = (
        "        // Server config: keep C++ MTProto engine active (Rust libtgrust.a bypasses C++ loopback/proxy/pacing hooks).\n"
        "        native_setRustEngine(currentAccount, false); // COLGRAM_CG72_DISABLE_RUST_MTPROTO = 1\n"
        if "native_setRustEngine(" in _conn_mgr_norm
        else ""
    )
    _conn_eff_push_line = (
        "        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();"
        if (_conn_has_eff_push or "native_setRustEngine(" not in _conn_mgr_norm)
        else ""
    )
    _conn_repl_tail = (
        f"{_conn_rust_guard_line}{_conn_eff_push_line}"
        if _conn_eff_push_line
        else _conn_rust_guard_line.rstrip("\n")
    )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """        if (packageId == null) {
            packageId = "";
        }

        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
        }
        // Server config: keep C++ MTProto engine active (Rust libtgrust.a bypasses C++ loopback/proxy/pacing hooks).
        native_setRustEngine(currentAccount, false); // COLGRAM_CG72_DISABLE_RUST_MTPROTO = 1""",
            """        if (packageId == null) {
            packageId = "";
        }

        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
        }
        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();""",
            """        if (packageId == null) {
            packageId = "";
        }

        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
            packageId = "org.telegram.messenger";
            regId = "";
            cFingerprint = "";
            timezoneOffset = 0;
        }
        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();""",
            """        if (packageId == null) {
            packageId = "";
        }

        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
            packageId = "org.telegram.messenger";
            if (!enablePushConnection) {
                regId = "";
            }
            cFingerprint = "";
            timezoneOffset = 0;
        }
        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();""",
            """        if (packageId == null) {
            packageId = "";
        }

        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
        }
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            installer = "com.android.vending";
            packageId = "org.telegram.messenger";
            if (!enablePushConnection) {
                regId = "";
            }
            cFingerprint = "";
            timezoneOffset = 0;
        }
        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();""",
            """        if (packageId == null) {
            packageId = "";
        }

        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            packageId = "org.telegram.messenger";
            if (!enablePushConnection) {
                regId = "";
            }
            cFingerprint = "";
            timezoneOffset = 0;
        }
        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();""",
            """        if (packageId == null) {
            packageId = "";
        }

        // Server config: the account's sessions run on the Rust MTProto engine (jni/tgnet/EngineHost.h).
        // Read at each account's first init, so a change takes effect after a restart.
        native_setRustEngine(currentAccount, false); // COLGRAM_CG72_DISABLE_RUST_MTPROTO = 1
        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();""",
            """        if (packageId == null) {
            packageId = "";
        }

        // Server config: the account's sessions run on the Rust MTProto engine (jni/tgnet/EngineHost.h).
        // Read at each account's first init, so a change takes effect after a restart.
        native_setRustEngine(currentAccount, isMtprotoEngineEnabled(currentAccount));
        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();""",
            """        if (packageId == null) {
            packageId = "";
        }

        // Server config: the account's sessions run on the Rust MTProto engine (jni/tgnet/EngineHost.h).
        // Read at each account's first init, so a change takes effect after a restart.
        native_setRustEngine(currentAccount, false); // COLGRAM_CG72_DISABLE_RUST_MTPROTO = 1""",
            """        if (packageId == null) {
            packageId = "";
        }

        // Server config: the account's sessions run on the Rust MTProto engine (jni/tgnet/EngineHost.h).
        // Read at each account's first init, so a change takes effect after a restart.
        native_setRustEngine(currentAccount, isMtprotoEngineEnabled(currentAccount));""",
            """        if (packageId == null) {
            packageId = "";
        }

        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();""",
        ],
        f"""        if (packageId == null) {{
            packageId = "";
        }}

        regId = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(regId);
        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);
        appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {{
            packageId = "org.telegram.messenger";
            if (!enablePushConnection) {{
                regId = "";
            }}
            cFingerprint = "";
            timezoneOffset = 0;
        }}
{_conn_repl_tail}""",
        "ConnectionsManager.java strip fake installer, normalize identity, and gate max-anonymity native_init overrides",
        superseded_marker='            installer = "";\n            regId = "";',
    )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """    public static int getInitFlags() {
        if (ColgramGuestProxyService.inProbeProcess()) return 0;
        int flags = 0;
        EmuDetector detector = EmuDetector.with(ApplicationLoader.applicationContext);""",
            """    public static int getInitFlags() {
        if (ColgramGuestProxyService.inProbeProcess()) return 0;
        if (org.colgram.core.ColgramConfig.isCloakEnabled()) return 0;
        int flags = 0;
        EmuDetector detector = EmuDetector.with(ApplicationLoader.applicationContext);""",
        ],
        """    public static int getInitFlags() {
        if (ColgramGuestProxyService.inProbeProcess()) return 0;
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) return 0;
        int flags = 0;
        EmuDetector detector = EmuDetector.with(ApplicationLoader.applicationContext);""",
        "ConnectionsManager.java skip EmuDetector only under max-anonymity",
    )
    if "class ResolveHostByNameTask" in _conn_mgr_norm:
        _patch_eol_variants(
            eol_patch_fn,
            conn_mgr,
            [
                """            if (org.colgram.core.ColgramConfig.isDohEnabled()) {
                    try {
                        java.net.InetAddress[] doh = org.colgram.core.ColgramDohResolver.resolve(currentHostName);
                        if (doh != null && doh.length > 0) {
                            ArrayList<String> addresses = new ArrayList<>(doh.length);
                            for (java.net.InetAddress addr : doh) {
                                if (addr != null) addresses.add(addr.getHostAddress());
                            }
                            if (!addresses.isEmpty()) {
                                return new ResolvedDomain(addresses, SystemClock.elapsedRealtime());
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (org.colgram.core.ColgramConfig.isDohEnabled()
                        && (org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                                || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled())) {
                    try {
                        InetAddress[] doh = org.colgram.core.ColgramDohResolver.resolve(currentHostName);
                        if (doh != null && doh.length > 0) {
                            ArrayList<String> addresses = new ArrayList<>(doh.length);
                            for (InetAddress addr : doh) {
                                if (addr != null) addresses.add(addr.getHostAddress());
                            }
                            if (!addresses.isEmpty()) {
                                return new ResolvedDomain(addresses, SystemClock.elapsedRealtime());
                            }
                        }
                    } catch (Throwable ignored) {}
                    return null;
                }
                ByteArrayOutputStream outbuf = null;
                InputStream httpConnectionStream = null;
                boolean done = false;
                try {
                    URL downloadUrl = new URL("https://www.google.com/resolve?name=" + currentHostName + "&type=A");""",
                """            if (org.colgram.core.ColgramConfig.isDohEnabled()) {
                    try {
                        java.net.InetAddress[] doh = org.colgram.core.ColgramDohResolver.resolve(currentHostName);
                        if (doh != null && doh.length > 0) {
                            ArrayList<String> addresses = new ArrayList<>(doh.length);
                            for (java.net.InetAddress addr : doh) {
                                if (addr != null) addresses.add(addr.getHostAddress());
                            }
                            if (!addresses.isEmpty()) {
                                return new ResolvedDomain(addresses, SystemClock.elapsedRealtime());
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                ByteArrayOutputStream outbuf = null;
                InputStream httpConnectionStream = null;
                boolean done = false;
                try {
                    URL downloadUrl = new URL("https://www.google.com/resolve?name=" + currentHostName + "&type=A");""",
                """            if (org.colgram.core.ColgramConfig.isDohEnabled()
                        && (org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                                || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled())) {
                    try {
                        InetAddress[] doh = org.colgram.core.ColgramDohResolver.resolve(currentHostName);
                        if (doh != null && doh.length > 0) {
                            ArrayList<String> addresses = new ArrayList<>(doh.length);
                            for (InetAddress addr : doh) {
                                if (addr != null) addresses.add(addr.getHostAddress());
                            }
                            if (!addresses.isEmpty()) {
                                return new ResolvedDomain(addresses, SystemClock.elapsedRealtime());
                            }
                        }
                    } catch (Throwable ignored) {}
                    return null;
                }
                ByteArrayOutputStream outbuf = null;
                InputStream httpConnectionStream = null;
                boolean done = false;
                try {
                    URL downloadUrl = new URL("https://www.google.com/resolve?name=" + currentHostName + "&type=A");""",
                """            ByteArrayOutputStream outbuf = null;
                InputStream httpConnectionStream = null;
                boolean done = false;
                try {
                    URL downloadUrl = new URL("https://www.google.com/resolve?name=" + currentHostName + "&type=A");""",
            ],
            """            if (org.colgram.core.ColgramConfig.isDohEnabled()) {
                    try {
                        InetAddress[] doh = org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()
                                ? org.colgram.core.ColgramDohResolver.resolve(currentHostName)
                                : org.colgram.core.ColgramDohResolver.resolveOrSystem(currentHostName);
                        if (doh != null && doh.length > 0) {
                            ArrayList<String> addresses = new ArrayList<>(doh.length);
                            for (InetAddress addr : doh) {
                                if (addr != null) addresses.add(addr.getHostAddress());
                            }
                            if (!addresses.isEmpty()) {
                                return new ResolvedDomain(addresses, SystemClock.elapsedRealtime());
                            }
                        }
                    } catch (Throwable ignored) {}
                    if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()
                            || org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()) {
                        return null;
                    }
                }
                ByteArrayOutputStream outbuf = null;
                InputStream httpConnectionStream = null;
                boolean done = false;
                try {
                    URL downloadUrl = new URL("https://www.google.com/resolve?name=" + currentHostName + "&type=A");""",
            "ConnectionsManager.java block direct google.com/resolve and system DNS in ResolveHostByNameTask",
        )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """                    java.net.InetAddress pinned = org.colgram.core.ColgramDohResolver.resolveOrNull(host);
                    if (pinned != null) {
                        String pinnedIp = pinned.getHostAddress();
                        String file = (url.getFile() == null || url.getFile().isEmpty()) ? "/" : url.getFile();
                        URL pinnedUrl = new URL("https", pinnedIp, url.getPort() > 0 ? url.getPort() : 443, file);
                        javax.net.ssl.HttpsURLConnection conn =
                                (javax.net.ssl.HttpsURLConnection) pinnedUrl.openConnection(java.net.Proxy.NO_PROXY);
                        conn.setRequestProperty("Host", host);
                        conn.setSSLSocketFactory(
                                org.colgram.core.ColgramDohResolver.createSniFragmentingFactory(pinnedIp, host, null));"""
        ],
        """                    android.net.VpnService sysVpn = org.colgram.core.ColgramDpiBypass.activeSystemDpiVpn();
                    org.colgram.core.ColgramDohResolver.SocketProtector protector =
                            sysVpn != null ? sysVpn::protect : null;
                    java.net.InetAddress pinned = sysVpn != null
                            ? org.colgram.core.ColgramDohResolver.resolveProtected(host, protector, sysVpn::protect)
                            : org.colgram.core.ColgramDohResolver.resolveOrNull(host);
                    if (pinned != null) {
                        String pinnedIp = pinned.getHostAddress();
                        String file = (url.getFile() == null || url.getFile().isEmpty()) ? "/" : url.getFile();
                        URL pinnedUrl = new URL("https", pinnedIp, url.getPort() > 0 ? url.getPort() : 443, file);
                        javax.net.ssl.HttpsURLConnection conn =
                                (javax.net.ssl.HttpsURLConnection) pinnedUrl.openConnection(java.net.Proxy.NO_PROXY);
                        conn.setRequestProperty("Host", host);
                        conn.setSSLSocketFactory(
                                org.colgram.core.ColgramDohResolver.createSniFragmentingFactory(pinnedIp, host, protector));""",
        "ConnectionsManager.java protect openColgramBypassDnsConnection sockets when system VPN active",
    )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """            URLConnection conn = url.openConnection();
            conn.addRequestProperty("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 10_0 like Mac OS X) AppleWebKit/602.1.38 (KHTML, like Gecko) Version/10.0 Mobile/14A5297c Safari/602.1");""",
            """            if (org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                    || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
                throw new java.io.IOException("Direct DNS endpoint blocked under strict privacy policy");
            }
            URLConnection conn = url.openConnection();
            conn.addRequestProperty("User-Agent", org.colgram.core.ColgramPolymorphicStealth.pickBrowserUserAgent());""",
        ],
        """            if (org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                    || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()
                    || org.colgram.core.ColgramDpiBypass.activeSystemDpiVpn() != null) {
                throw new java.io.IOException("Direct DNS endpoint blocked under strict privacy policy");
            }
            URLConnection conn = url.openConnection();
            conn.addRequestProperty("User-Agent", org.colgram.core.ColgramPolymorphicStealth.pickBrowserUserAgent());""",
        "ConnectionsManager.java block direct openColgramBypassDnsConnection fallback under strict privacy",
    )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """    public static void onIntegrityCheckClassic(final int currentAccount, final int requestToken, final String project, final String nonce) {
        if (ColgramGuestProxyService.inProbeProcess()) return;
        AndroidUtilities.runOnUIThread(() -> {""",
            """    public static void onIntegrityCheckClassic(final int currentAccount, final int requestToken, final String project, final String nonce) {
        if (ColgramGuestProxyService.inProbeProcess()) return;
        if (org.colgram.core.ColgramConfig.isCloakEnabled() || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            native_receivedIntegrityCheckClassic(currentAccount, requestToken, nonce, "PLAYINTEGRITY_FAILED_EXCEPTION_UNAVAILABLE");
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {""",
        ],
        """    public static void onIntegrityCheckClassic(final int currentAccount, final int requestToken, final String project, final String nonce) {
        if (ColgramGuestProxyService.inProbeProcess()) return;
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            native_receivedIntegrityCheckClassic(currentAccount, requestToken, nonce, "PLAYINTEGRITY_FAILED_EXCEPTION_UNAVAILABLE");
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {""",
        "ConnectionsManager.java stub Play Integrity only under max-anonymity",
        superseded_marker='if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() || org.colgram.core.ColgramConfig.isCloakEnabled()) {\n            native_receivedIntegrityCheckClassic(',
    )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """        if (colgramInstantWake) {
            if (lastPauseTime != 0 || appPaused) {
                resumeNetworkMaybe();
            }
            if (connectionState != ConnectionStateConnected) {
                checkConnection();
            }
            if (!org.colgram.core.ColgramDpiBypass.isBound()
                    && org.colgram.core.ColgramConfig.isBuiltinProxyEnabled()) {
                try {
                    org.colgram.core.ColgramDpiBypass.restartIfDead();
                } catch (Throwable ignored) {}
            }
        }""",
        ],
        """        if (colgramInstantWake && (lastPauseTime != 0 || appPaused)) {
            resumeNetworkMaybe();
        }""",
        "ConnectionsManager.java keep pre-send instant wake non-blocking",
    )
    # Telegram 13.4.6: keep C++ MTProto engine active (Rust libtgrust.a bypassed C++ hooks).
    # Telegram 13.5.0+: Rust-only MTProto engine; native_setRustEngine was removed upstream.
    if "native_setRustEngine(" in _conn_mgr_norm:
        _safe_patch_eol_variants(
            eol_patch_fn,
            conn_mgr,
            [
                """        native_setRustEngine(currentAccount, isMtprotoEngineEnabled(currentAccount));""",
                """        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();
        native_init(""",
            ],
            """        native_setRustEngine(currentAccount, false); // COLGRAM_CG72_DISABLE_RUST_MTPROTO = 1
        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();
        native_init(""",
            "ConnectionsManager.java force C++ MTProto engine (disable Rust engine bypass) (CG72)",
            superseded_marker="COLGRAM_CG72_DISABLE_RUST_MTPROTO = 1",
        )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """            native_sendRequest(currentAccount, buffer.address, flags, datacenterId, connectionType, immediate, requestToken, downloadSize);
        } catch (Exception e) {""",
            """            native_sendRequest(currentAccount, buffer.address, flags, datacenterId, connectionType, immediate, requestToken, downloadSize);
            if (colgramInstantWake) {
                final boolean colgramNeedConnCheck = colgramIsRawDisconnected();
                final boolean colgramNeedBypassWake = !org.colgram.core.ColgramDpiBypass.isBound()
                        && org.colgram.core.ColgramConfig.isBuiltinProxyEnabled();
                if (colgramNeedConnCheck || colgramNeedBypassWake) {
                    Utilities.globalQueue.postRunnable(() -> {
                        if (colgramNeedConnCheck) {
                            checkConnection();
                        }
                        if (colgramNeedBypassWake) {
                            try {
                                org.colgram.core.ColgramDpiBypass.restartIfDead();
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            }
        } catch (Exception e) {""",
        ],
        """            native_sendRequest(currentAccount, buffer.address, flags, datacenterId, connectionType, immediate, requestToken, downloadSize);
            if (colgramInstantWake) {
                final boolean colgramNeedConnCheck = colgramIsRawDisconnected();
                final boolean colgramNeedBypassWake = org.colgram.core.ColgramHookHandler.canAutoRestartDpiBypass()
                        && !org.colgram.core.ColgramDpiBypass.isBound();
                if (colgramNeedConnCheck || colgramNeedBypassWake) {
                    Utilities.globalQueue.postRunnable(() -> {
                        if (colgramNeedConnCheck) {
                            checkConnection();
                        }
                        if (colgramNeedBypassWake) {
                            try {
                                org.colgram.core.ColgramDpiBypass.restartIfDead();
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            }
        } catch (Exception e) {""",
        "ConnectionsManager.java offload checkConnection and bypass restart guarded by canAutoRestartDpiBypass",
        superseded_marker="colgramWakeNow - colgramLastInstantConnCheckMs >= 4_000L",
    )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """                    final TLObject finalResponse = resp;
                    final TLRPC.TL_error finalError = error;
                    if (finalError == null && onComplete != null && colgramIsDirectSendResponseSafe(object)) {
                        onComplete.run(finalResponse, null);
                        if (colgramTriggersOnline && org.colgram.core.ColgramHookHandler.shouldStayOffline()) {
                            Utilities.stageQueue.postRunnable(() -> AccountInstance.getInstance(currentAccount).getMessagesController().scheduleGhostOfflineAfterActivity());
                        }
                    } else {
                        Utilities.stageQueue.postRunnable(() -> {
                            if (onComplete != null) {
                                onComplete.run(finalResponse, finalError);
                            } else if (onCompleteTimestamp != null) {
                                onCompleteTimestamp.run(finalResponse, finalError, timestamp);
                            } else if (finalResponse instanceof TLRPC.Updates) {
                                KeepAliveJob.finishJob();
                                AccountInstance.getInstance(currentAccount).getMessagesController().processUpdates((TLRPC.Updates) finalResponse, false);
                            }
                            if (finalResponse != null) {
                                finalResponse.freeResources();
                            }
                            if (colgramTriggersOnline && finalError == null && org.colgram.core.ColgramHookHandler.shouldStayOffline()) {
                                AccountInstance.getInstance(currentAccount).getMessagesController().scheduleGhostOfflineAfterActivity();
                            }
                        });
                    }""",
        ],
        """                    final TLObject finalResponse = resp;
                    final TLRPC.TL_error finalError = error;
                    Utilities.stageQueue.postRunnable(() -> {
                        if (onComplete != null) {
                            onComplete.run(finalResponse, finalError);
                        } else if (onCompleteTimestamp != null) {
                            onCompleteTimestamp.run(finalResponse, finalError, timestamp);
                        } else if (finalResponse instanceof TLRPC.Updates) {
                            KeepAliveJob.finishJob();
                            AccountInstance.getInstance(currentAccount).getMessagesController().processUpdates((TLRPC.Updates) finalResponse, false);
                        }
                        if (finalResponse != null) {
                            finalResponse.freeResources();
                        }
                        if (colgramTriggersOnline && finalError == null && org.colgram.core.ColgramHookHandler.shouldStayOffline()) {
                            AccountInstance.getInstance(currentAccount).getMessagesController().scheduleGhostOfflineAfterActivity();
                        }
                    });""",
        "ConnectionsManager.java dispatch all inbound responses via stageQueue and always call freeResources",
        superseded_marker=("// colgram-cg44-bypass-stagequeue-callback", "SimBindController.ERROR_REQUIRED.equals(error.text)"),
    )
    eol_patch_fn(
        conn_mgr,
        """    public int getConnectionState() {
        if (connectionState == ConnectionStateConnected && isUpdating) {
            return ConnectionStateUpdating;
        }
        return connectionState;
    }""",
        """    public int getConnectionState() {
        if (connectionState == ConnectionStateConnected && isUpdating) {
            return ConnectionStateUpdating;
        }
        return connectionState;
    }

    public boolean colgramIsRawDisconnected() {
        return connectionState != ConnectionStateConnected;
    }""",
        "ConnectionsManager.java add colgramIsRawDisconnected()",
    )

    # 3b. SendMessagesHelper.java: keep UI-thread instant-send preparation non-blocking and
    #     remove redundant second messageReceivedByServer broadcasts after storageQueue.
    send_helper = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "SendMessagesHelper.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        send_helper,
        [
            """        ConnectionsManager connectionsManager = getConnectionsManager();
        if (connectionsManager.getPauseTime() != 0) {
            connectionsManager.resumeNetworkMaybe();
        }
        if (connectionsManager.colgramIsRawDisconnected()) {
            Utilities.globalQueue.postRunnable(connectionsManager::checkConnection);
        }""",
            """        ConnectionsManager connectionsManager = getConnectionsManager();
        if (connectionsManager.getPauseTime() != 0 || connectionsManager.getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
            connectionsManager.resumeNetworkMaybe();
            connectionsManager.checkConnection();
        }""",
        ],
        """        // colgram-cg42-no-dup-instant-checkconn
        ConnectionsManager connectionsManager = getConnectionsManager();
        if (connectionsManager.getPauseTime() != 0) {
            connectionsManager.resumeNetworkMaybe();
        }""",
        "SendMessagesHelper.java remove duplicate unthrottled checkConnection() from colgramPrepareInstantSend() (CG42)",
        superseded_marker="// colgram-cg42-no-dup-instant-checkconn",
    )
    eol_patch_fn(
        send_helper,
        """                                    getMediaDataController().increasePeerRaiting(newMsgObj.dialog_id);
                                    getNotificationCenter().postNotificationName(NotificationCenter.messageReceivedByServer, oldId, newMsgObj.id, newMsgObj, newMsgObj.dialog_id, grouped_id, existFlags, finalCurrentSchedule);
                                    getNotificationCenter().postNotificationName(NotificationCenter.messageReceivedByServer2, oldId, newMsgObj.id, newMsgObj, newMsgObj.dialog_id, grouped_id, existFlags, finalCurrentSchedule);
                                    processSentMessage(oldId);""",
        """                                    getMediaDataController().increasePeerRaiting(newMsgObj.dialog_id);
                                    processSentMessage(oldId);""",
        "SendMessagesHelper.java remove redundant second messageReceivedByServer in performSendMessageRequestMulti",
    )
    eol_patch_fn(
        send_helper,
        """                                    AndroidUtilities.runOnUIThread(() -> {
                                        getMediaDataController().increasePeerRaiting(newMsgObj.dialog_id);
                                        getNotificationCenter().postNotificationName(NotificationCenter.messageReceivedByServer, oldId, newMsgObj.id, newMsgObj, newMsgObj.dialog_id, 0L, existFlags, scheduled);
                                        getNotificationCenter().postNotificationName(NotificationCenter.messageReceivedByServer2, oldId, newMsgObj.id, newMsgObj, newMsgObj.dialog_id, 0L, existFlags, scheduled);
                                        processSentMessage(oldId);
                                        removeFromSendingMessages(oldId, scheduled);
                                    });""",
        """                                    AndroidUtilities.runOnUIThread(() -> {
                                        getMediaDataController().increasePeerRaiting(newMsgObj.dialog_id);
                                        processSentMessage(oldId);
                                        removeFromSendingMessages(oldId, scheduled);
                                    });""",
        "SendMessagesHelper.java remove redundant second messageReceivedByServer in performSendMessageRequest",
    )

    # 4. MessagesController.java: never permanently mark dialogsEndReached on offline/network error; retry on reconnect.
    msgs_ctrl = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java"
    )
    eol_patch_fn(
        msgs_ctrl,
        "    private SparseBooleanArray dialogsEndReached = new SparseBooleanArray();",
        """    private SparseBooleanArray dialogsEndReached = new SparseBooleanArray();
    private final SparseBooleanArray colgramDialogsRetryPending = new SparseBooleanArray();""",
        "MessagesController.java add colgramDialogsRetryPending field",
    )
    eol_patch_fn(
        msgs_ctrl,
        "            getNotificationCenter().addObserver(messagesController, NotificationCenter.updateMessageMedia);",
        """            getNotificationCenter().addObserver(messagesController, NotificationCenter.updateMessageMedia);
            getNotificationCenter().addObserver(messagesController, NotificationCenter.didUpdateConnectionState);""",
        "MessagesController.java observe didUpdateConnectionState",
    )
    _patch_eol_variants(
        eol_patch_fn,
        msgs_ctrl,
        ["        } else if (id == NotificationCenter.currentUserPremiumStatusChanged) {"],
        """        } else if (id == NotificationCenter.didUpdateConnectionState) {
            if (getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected
                    && colgramDialogsRetryPending.size() > 0) {
                for (int i = 0; i < colgramDialogsRetryPending.size(); i++) {
                    if (colgramDialogsRetryPending.valueAt(i)) {
                        int retryFolderId = colgramDialogsRetryPending.keyAt(i);
                        colgramDialogsRetryPending.put(retryFolderId, false);
                        loadDialogs(retryFolderId, 0, 100, false);
                    }
                }
            }
        } else if (id == NotificationCenter.currentUserPremiumStatusChanged) {""",
        "MessagesController.java retry pending dialogs on connection restore",
        superseded_marker="// colgram-cg36-clear-cooldown-on-connect",
    )
    if os.path.exists(msgs_ctrl):
        with open(msgs_ctrl, "r", encoding="utf-8", errors="ignore") as _mc_f:
            _mc_src = _mc_f.read()
        if "                if (error == null) {\n                    colgramDialogsRetryPending.put(folderId, false);" in _mc_src.replace("\r\n", "\n"):
            eol_patch_fn(
                msgs_ctrl,
                """                if (error == null) {
                    colgramDialogsRetryPending.put(folderId, false);
                    TLRPC.messages_Dialogs dialogsRes = (TLRPC.messages_Dialogs) response;""",
                """                if (error == null) {
                    AndroidUtilities.runOnUIThread(() -> colgramDialogsRetryPending.put(folderId, false));
                    TLRPC.messages_Dialogs dialogsRes = (TLRPC.messages_Dialogs) response;""",
                "MessagesController.java upgrade colgramDialogsRetryPending clear onto UI thread",
            )
    eol_patch_fn(
        msgs_ctrl,
        """                if (error == null) {
                    TLRPC.messages_Dialogs dialogsRes = (TLRPC.messages_Dialogs) response;
                    processLoadedDialogs(dialogsRes, null, null, folderId, 0, count, 0, false, false, false);
                    if (onEmptyCallback != null && dialogsRes.dialogs.isEmpty()) {
                        AndroidUtilities.runOnUIThread(onEmptyCallback);
                    }
                } else {
                    AndroidUtilities.runOnUIThread(() -> {
                        loadingDialogs.put(folderId, false);
                        dialogsEndReached.put(folderId, true);
                        getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);
                    });
                }""",
        """                if (error == null) {
                    AndroidUtilities.runOnUIThread(() -> colgramDialogsRetryPending.put(folderId, false));
                    TLRPC.messages_Dialogs dialogsRes = (TLRPC.messages_Dialogs) response;
                    processLoadedDialogs(dialogsRes, null, null, folderId, 0, count, 0, false, false, false);
                    if (onEmptyCallback != null && dialogsRes.dialogs.isEmpty()) {
                        AndroidUtilities.runOnUIThread(onEmptyCallback);
                    }
                } else {
                    AndroidUtilities.runOnUIThread(() -> {
                        loadingDialogs.put(folderId, false);
                        colgramDialogsRetryPending.put(folderId, true);
                        getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);
                    });
                }""",
        "MessagesController.java replace dialogsEndReached on error with colgramDialogsRetryPending",
    )
    _patch_eol_variants(
        eol_patch_fn,
        msgs_ctrl,
        [
            """            if (mode == ChatActivity.MODE_WELCOME_MESSAGES) {
                TL_ephemeral.TL_getWelcomeMessages req = new TL_ephemeral.TL_getWelcomeMessages();
                req.peer = getInputPeer(dialogId);
                req.hash = hash;
                final int reqId = getConnectionsManager().sendRequestTyped(req, (res, error) -> {
                    if (res != null) {
                        if (res instanceof TL_ephemeral.TL_welcomeMessagesNotModified) {
                            return;
                        }

                        final TLRPC.TL_messages_messages result = new TLRPC.TL_messages_messages();
                        for (TL_ephemeral.EphemeralMessage message : res.messages) {
                            result.messages.add(EphemeralMessagesHelper.convertEphemeralToFakeDefault(message));
                        }
                        processLoadedMessages(result, result.messages.size(), dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                    } else if (error != null) {
                        processLoadedMessages(new TLRPC.TL_messages_messages(), 0, dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, true, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                    }
                });""",
        ],
        """            if (mode == ChatActivity.MODE_WELCOME_MESSAGES) {
                TL_ephemeral.TL_getWelcomeMessages req = new TL_ephemeral.TL_getWelcomeMessages();
                req.peer = getInputPeer(dialogId);
                req.hash = hash;
                final int reqId = getConnectionsManager().sendRequestTyped(req, (res, error) -> {
                    if (res != null) {
                        if (res instanceof TL_ephemeral.TL_welcomeMessagesNotModified) {
                            return;
                        }

                        final TLRPC.TL_messages_messages result = new TLRPC.TL_messages_messages();
                        for (TL_ephemeral.EphemeralMessage message : res.messages) {
                            result.messages.add(EphemeralMessagesHelper.convertEphemeralToFakeDefault(message));
                        }
                        processLoadedMessages(result, result.messages.size(), dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                    } else if (error != null) {
                        if ("BOT_METHOD_INVALID".equals(error.text)) {
                            processLoadedMessages(new TLRPC.TL_messages_messages(), 0, dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, true, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                        } else {
                            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));
                        }
                    }
                });""",
        "MessagesController.java gate MODE_WELCOME_MESSAGES empty isEnd on BOT_METHOD_INVALID",
    )
    _patch_eol_variants(
        eol_patch_fn,
        msgs_ctrl,
        [
            """            } else if (mode == ChatActivity.MODE_QUICK_REPLIES) {
                TLRPC.TL_messages_getQuickReplyMessages req = new TLRPC.TL_messages_getQuickReplyMessages();
                req.shortcut_id = (int) threadMessageId;
                req.hash = hash;
                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {
                    if (response != null) {
                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                        if (res instanceof TLRPC.TL_messages_messagesNotModified) {
                            return;
                        }
                        processLoadedMessages(res, res.messages.size(), dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                    } else if (error != null) {
                        processLoadedMessages(new TLRPC.TL_messages_messages(), 0, dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, true, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                    }
                });""",
        ],
        """            } else if (mode == ChatActivity.MODE_QUICK_REPLIES) {
                TLRPC.TL_messages_getQuickReplyMessages req = new TLRPC.TL_messages_getQuickReplyMessages();
                req.shortcut_id = (int) threadMessageId;
                req.hash = hash;
                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {
                    if (response != null) {
                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                        if (res instanceof TLRPC.TL_messages_messagesNotModified) {
                            return;
                        }
                        processLoadedMessages(res, res.messages.size(), dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                    } else if (error != null) {
                        if ("BOT_METHOD_INVALID".equals(error.text)) {
                            processLoadedMessages(new TLRPC.TL_messages_messages(), 0, dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, true, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                        } else {
                            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));
                        }
                    }
                });""",
        "MessagesController.java gate MODE_QUICK_REPLIES empty isEnd on BOT_METHOD_INVALID",
    )
    _patch_eol_variants(
        eol_patch_fn,
        msgs_ctrl,
        [
            """            } else if (mode == ChatActivity.MODE_SCHEDULED) {
                final TLRPC.TL_messages_getScheduledHistory req = new TLRPC.TL_messages_getScheduledHistory();
                req.peer = getInputPeer(dialogId);
                req.hash = hash;
                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {
                    if (response != null) {
                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                        if (res instanceof TLRPC.TL_messages_messagesNotModified) {
                            return;
                        }
                        int mid = max_id;
                        if (offset_date != 0 && !res.messages.isEmpty()) {
                            mid = res.messages.get(res.messages.size() - 1).id;
                            for (int a = res.messages.size() - 1; a >= 0; a--) {
                                TLRPC.Message message = res.messages.get(a);
                                if (message.date > offset_date) {
                                    mid = message.id;
                                    break;
                                }
                            }
                        }
                        processLoadedMessages(res, res.messages.size(), dialogId, mergeDialogId, count, mid, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                    } else if (error != null) {
                        processLoadedMessages(new TLRPC.TL_messages_messages(), 0, dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, true, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                    }
                });""",
            """            } else if (mode == ChatActivity.MODE_SCHEDULED) {
                final TLRPC.TL_messages_getScheduledHistory req = new TLRPC.TL_messages_getScheduledHistory();
                req.peer = getInputPeer(dialogId);
                req.hash = hash;
                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {
                    if (response != null) {
                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                        if (res instanceof TLRPC.TL_messages_messagesNotModified) {
                            return;
                        }
                        int mid = max_id;
                        if (offset_date != 0 && !res.messages.isEmpty()) {
                            mid = res.messages.get(res.messages.size() - 1).id;
                            for (int a = res.messages.size() - 1; a >= 0; a--) {
                                TLRPC.Message message = res.messages.get(a);
                                if (message.date > offset_date) {
                                    mid = message.id;
                                    break;
                                }
                            }
                        }
                        processLoadedMessages(res, res.messages.size(), dialogId, mergeDialogId, count, mid, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                    } else if (error != null) {
                        if ("BOT_METHOD_INVALID".equals(error.text)) {
                            processLoadedMessages(new TLRPC.TL_messages_messages(), 0, dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, true, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                        } else {
                            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));
                        }
                    }
                });""",
        ],
        """            } else if (mode == ChatActivity.MODE_SCHEDULED) {
                final TLRPC.TL_messages_getScheduledHistory req = new TLRPC.TL_messages_getScheduledHistory();
                req.peer = getInputPeer(dialogId);
                req.hash = hash;
                int reqId = getConnectionsManager().sendRequest(req, (response, error) -> {
                    if (response != null) {
                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                        if (res instanceof TLRPC.TL_messages_messagesNotModified) {
                            return;
                        }
                        int mid = max_id;
                        if (offset_date != 0 && !res.messages.isEmpty()) {
                            mid = res.messages.get(res.messages.size() - 1).id;
                            for (int a = res.messages.size() - 1; a >= 0; a--) {
                                TLRPC.Message message = res.messages.get(a);
                                if (message.date > offset_date) {
                                    mid = message.id;
                                    break;
                                }
                            }
                        }
                        processLoadedMessages(res, res.messages.size(), dialogId, mergeDialogId, count, mid, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, false, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                    } else if (error != null) {
                        if ("BOT_METHOD_INVALID".equals(error.text) || "CHAT_ADMIN_REQUIRED".equals(error.text) || "CHANNEL_PRIVATE".equals(error.text) || "PEER_ID_INVALID".equals(error.text) || count == 1) {
                            processLoadedMessages(new TLRPC.TL_messages_messages(), 0, dialogId, mergeDialogId, count, max_id, offset_date, false, classGuid, first_unread, last_message_id, unread_count, last_date, load_type, true, mode, threadMessageId, loadIndex, queryFromServer, mentionsCount, processMessages, isTopic, null);
                        } else {
                            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.loadingMessagesFailed, classGuid, req, error));
                        }
                    }
                });""",
        "MessagesController.java gate MODE_SCHEDULED empty isEnd on BOT_METHOD_INVALID and non-admin/probe errors",
    )

    # 5. MediaDataController.java: keep fallback reactions in-memory only, retry with bounded backoff, guard SQLite & preloads.
    media_dc = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MediaDataController.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        media_dc,
        [
            """    private int reactionsUpdateDate;
    private boolean reactionsCacheGenerated;
    private boolean reactionsFallbackActive;
    private NotificationCenter.NotificationCenterDelegate colgramReactionsConnObserver;""",
            """    private int reactionsUpdateDate;
    private boolean reactionsCacheGenerated;""",
        ],
        """    private int reactionsUpdateDate;
    private boolean reactionsCacheGenerated;
    private boolean reactionsFallbackActive;
    private NotificationCenter.NotificationCenterDelegate colgramReactionsConnObserver;
    private int colgramReactionsRetryAttempt;
    private Runnable colgramReactionsRetryRunnable;""",
        "MediaDataController.java add reactionsFallbackActive and bounded retry fields",
    )
    if os.path.exists(media_dc):
        with open(media_dc, "r", encoding="utf-8", errors="ignore") as _mdc_f:
            _mdc_src = _mdc_f.read().replace("\r\n", "\n")
        if """                } else if (enabledReactionsList.isEmpty()) {
                    reactionsFallbackActive = true;
                    isLoadingReactions = false;
                    colgramApplyFallbackReactionsInMemory(buildDefaultFallbackReactions());
                    colgramEnsureReactionsConnectionObserver();""" in _mdc_src:
            eol_patch_fn(
                media_dc,
                """                } else if (enabledReactionsList.isEmpty()) {
                    reactionsFallbackActive = true;
                    isLoadingReactions = false;
                    colgramApplyFallbackReactionsInMemory(buildDefaultFallbackReactions());
                    colgramEnsureReactionsConnectionObserver();
                } else {""",
                """                } else if (enabledReactionsList.isEmpty() || reactionsFallbackActive) {
                    reactionsFallbackActive = true;
                    isLoadingReactions = false;
                    if (enabledReactionsList.isEmpty()) {
                        colgramApplyFallbackReactionsInMemory(buildDefaultFallbackReactions());
                    }
                    colgramEnsureReactionsConnectionObserver();
                } else {""",
                "MediaDataController.java re-arm reactions observer if reconnect retry fails",
            )
    _patch_eol_variants(
        eol_patch_fn,
        media_dc,
        [
            """            TLRPC.TL_messages_getAvailableReactions req = new TLRPC.TL_messages_getAvailableReactions();
            req.hash = reactionsFallbackActive ? 0 : (lastHash != null ? lastHash : reactionsUpdateHash);
            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                int date = (int) (System.currentTimeMillis() / 1000);
                if (response instanceof TLRPC.TL_messages_availableReactionsNotModified) {
                    if (reactionsFallbackActive) {
                        reactionsFallbackActive = false;
                        loadReactions(false, 0);
                    } else {
                        processLoadedReactions(null, 0, date, false);
                    }
                } else if (response instanceof TLRPC.TL_messages_availableReactions) {
                    reactionsFallbackActive = false;
                    colgramDetachReactionsConnectionObserver();
                    TLRPC.TL_messages_availableReactions r = (TLRPC.TL_messages_availableReactions) response;
                    processLoadedReactions(r.reactions, r.hash, date, false);
                } else if (enabledReactionsList.isEmpty() || reactionsFallbackActive) {
                    reactionsFallbackActive = true;
                    isLoadingReactions = false;
                    if (enabledReactionsList.isEmpty()) {
                        colgramApplyFallbackReactionsInMemory(buildDefaultFallbackReactions());
                    }
                    colgramEnsureReactionsConnectionObserver();
                } else {
                    isLoadingReactions = false;
                }
            }));""",
            """            TLRPC.TL_messages_getAvailableReactions req = new TLRPC.TL_messages_getAvailableReactions();
            req.hash = lastHash != null ? lastHash : reactionsUpdateHash;
            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                int date = (int) (System.currentTimeMillis() / 1000);
                if (response instanceof TLRPC.TL_messages_availableReactionsNotModified) {
                    processLoadedReactions(null, 0, date, false);
                } else if (response instanceof TLRPC.TL_messages_availableReactions) {
                    TLRPC.TL_messages_availableReactions r = (TLRPC.TL_messages_availableReactions) response;
                    processLoadedReactions(r.reactions, r.hash, date, false);
                } else if (enabledReactionsList.isEmpty()) {
                    processLoadedReactions(buildDefaultFallbackReactions(), 0, date, false);
                }
            }));""",
        ],
        """            TLRPC.TL_messages_getAvailableReactions req = new TLRPC.TL_messages_getAvailableReactions();
            req.hash = reactionsFallbackActive ? 0 : (lastHash != null ? lastHash : reactionsUpdateHash);
            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                int date = (int) (System.currentTimeMillis() / 1000);
                if (response instanceof TLRPC.TL_messages_availableReactionsNotModified) {
                    if (reactionsFallbackActive) {
                        reactionsFallbackActive = false;
                        loadReactions(false, 0);
                    } else {
                        colgramReactionsRetryAttempt = 0;
                        processLoadedReactions(null, 0, date, false);
                    }
                } else if (response instanceof TLRPC.TL_messages_availableReactions) {
                    reactionsFallbackActive = false;
                    colgramReactionsRetryAttempt = 0;
                    colgramDetachReactionsConnectionObserver();
                    TLRPC.TL_messages_availableReactions r = (TLRPC.TL_messages_availableReactions) response;
                    processLoadedReactions(r.reactions, r.hash, date, false);
                } else if (enabledReactionsList.isEmpty() || reactionsFallbackActive) {
                    reactionsFallbackActive = true;
                    isLoadingReactions = false;
                    if (enabledReactionsList.isEmpty()) {
                        colgramApplyFallbackReactionsInMemory(buildDefaultFallbackReactions());
                    }
                    colgramEnsureReactionsConnectionObserver();
                } else {
                    isLoadingReactions = false;
                }
            }));""",
        "MediaDataController.java avoid caching fallback reactions and retry with backoff",
    )
    _patch_eol_variants(
        eol_patch_fn,
        media_dc,
        [
            """    private List<TLRPC.TL_availableReaction> buildDefaultFallbackReactions() {""",
        ],
        """    private void colgramApplyFallbackReactionsInMemory(List<TLRPC.TL_availableReaction> fallback) {
        if (fallback == null) return;
        reactionsList.clear();
        reactionsMap.clear();
        enabledReactionsList.clear();
        reactionsList.addAll(fallback);
        for (int i = 0; i < reactionsList.size(); i++) {
            TLRPC.TL_availableReaction item = reactionsList.get(i);
            item.positionInList = i;
            reactionsMap.put(item.reaction, item);
            if (!item.inactive) {
                enabledReactionsList.add(item);
            }
        }
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.reactionsDidLoad);
    }

    private void colgramEnsureReactionsConnectionObserver() {
        if (colgramReactionsConnObserver == null) {
            colgramReactionsConnObserver = (id, account, args) -> {
                if (id == NotificationCenter.didUpdateConnectionState
                        && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected) {
                    colgramDetachReactionsConnectionObserver();
                    if (reactionsFallbackActive && !isLoadingReactions) {
                        loadReactions(false, 0);
                    }
                }
            };
            getNotificationCenter().addObserver(colgramReactionsConnObserver, NotificationCenter.didUpdateConnectionState);
        }
        if (reactionsFallbackActive && colgramReactionsRetryAttempt < 5 && colgramReactionsRetryRunnable == null) {
            final int attempt = colgramReactionsRetryAttempt;
            final long delayMs = (getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected)
                    ? 1500L
                    : (attempt <= 0 ? 3000L : (attempt == 1 ? 8000L : 20000L));
            colgramReactionsRetryAttempt = attempt + 1;
            colgramReactionsRetryRunnable = () -> {
                colgramReactionsRetryRunnable = null;
                if (reactionsFallbackActive && !isLoadingReactions) {
                    loadReactions(false, 0);
                }
            };
            AndroidUtilities.runOnUIThread(colgramReactionsRetryRunnable, delayMs);
        }
    }

    private void colgramDetachReactionsConnectionObserver() {
        if (colgramReactionsConnObserver != null) {
            getNotificationCenter().removeObserver(colgramReactionsConnObserver, NotificationCenter.didUpdateConnectionState);
            colgramReactionsConnObserver = null;
        }
        if (colgramReactionsRetryRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(colgramReactionsRetryRunnable);
            colgramReactionsRetryRunnable = null;
        }
    }

    private List<TLRPC.TL_availableReaction> buildDefaultFallbackReactions() {""",
        "MediaDataController.java add fallback & bounded exponential retry helpers",
    )
    _patch_eol_variants(
        eol_patch_fn,
        media_dc,
        [
            """    private void colgramEnsureReactionsConnectionObserver() {
        if (colgramReactionsConnObserver == null) {
            colgramReactionsConnObserver = (id, account, args) -> {
                if (id == NotificationCenter.didUpdateConnectionState
                        && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected) {
                    colgramDetachReactionsConnectionObserver();
                    if (reactionsFallbackActive && !isLoadingReactions) {
                        loadReactions(false, 0);
                    }
                }
            };
            getNotificationCenter().addObserver(colgramReactionsConnObserver, NotificationCenter.didUpdateConnectionState);
        }
    }

    private void colgramDetachReactionsConnectionObserver() {
        if (colgramReactionsConnObserver != null) {
            getNotificationCenter().removeObserver(colgramReactionsConnObserver, NotificationCenter.didUpdateConnectionState);
            colgramReactionsConnObserver = null;
        }
    }""",
        ],
        """    private void colgramEnsureReactionsConnectionObserver() {
        if (colgramReactionsConnObserver == null) {
            colgramReactionsConnObserver = (id, account, args) -> {
                if (id == NotificationCenter.didUpdateConnectionState
                        && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected) {
                    colgramDetachReactionsConnectionObserver();
                    if (reactionsFallbackActive && !isLoadingReactions) {
                        loadReactions(false, 0);
                    }
                }
            };
            getNotificationCenter().addObserver(colgramReactionsConnObserver, NotificationCenter.didUpdateConnectionState);
        }
        if (reactionsFallbackActive && colgramReactionsRetryAttempt < 5 && colgramReactionsRetryRunnable == null) {
            final int attempt = colgramReactionsRetryAttempt;
            final long delayMs = (getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateConnected)
                    ? 1500L
                    : (attempt <= 0 ? 3000L : (attempt == 1 ? 8000L : 20000L));
            colgramReactionsRetryAttempt = attempt + 1;
            colgramReactionsRetryRunnable = () -> {
                colgramReactionsRetryRunnable = null;
                if (reactionsFallbackActive && !isLoadingReactions) {
                    loadReactions(false, 0);
                }
            };
            AndroidUtilities.runOnUIThread(colgramReactionsRetryRunnable, delayMs);
        }
    }

    private void colgramDetachReactionsConnectionObserver() {
        if (colgramReactionsConnObserver != null) {
            getNotificationCenter().removeObserver(colgramReactionsConnObserver, NotificationCenter.didUpdateConnectionState);
            colgramReactionsConnObserver = null;
        }
        if (colgramReactionsRetryRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(colgramReactionsRetryRunnable);
            colgramReactionsRetryRunnable = null;
        }
    }""",
        "MediaDataController.java upgrade reactions observer with bounded exponential retry",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        media_dc,
        [
            """    public void preloadDefaultReactions() {
        if (reactionsList == null || reactionsCacheGenerated || !LiteMode.isEnabled(LiteMode.FLAG_ANIMATED_EMOJI_REACTIONS)) {
            return;
        }
        if (currentAccount != UserConfig.selectedAccount) {
            return;
        }
        reactionsCacheGenerated = true;
        ArrayList<TLRPC.TL_availableReaction> arrayList = new ArrayList<>(reactionsList);
        int N = Math.min(arrayList.size(), 10);
        for (int i = 0; i < N; i++) {
            TLRPC.TL_availableReaction reaction = arrayList.get(i);
            preloadImage(ImageLocation.getForDocument(reaction.activate_animation), FileLoader.PRIORITY_LOW);
            preloadImage(ImageLocation.getForDocument(reaction.appear_animation), FileLoader.PRIORITY_LOW);
        }

        for (int i = 0; i < N; i++) {
            TLRPC.TL_availableReaction reaction = arrayList.get(i);
            preloadImage(ImageLocation.getForDocument(reaction.effect_animation), FileLoader.PRIORITY_LOW);
        }
    }""",
        ],
        """    public void preloadDefaultReactions() {
        if (reactionsFallbackActive || reactionsList == null || reactionsCacheGenerated
                || !LiteMode.isEnabled(LiteMode.FLAG_ANIMATED_EMOJI_REACTIONS)) {
            return;
        }
        if (currentAccount != UserConfig.selectedAccount) {
            return;
        }
        reactionsCacheGenerated = true;
        ArrayList<TLRPC.TL_availableReaction> arrayList = new ArrayList<>(reactionsList);
        int N = Math.min(arrayList.size(), 10);
        for (int i = 0; i < N; i++) {
            TLRPC.TL_availableReaction reaction = arrayList.get(i);
            if (reaction == null) continue;
            if (reaction.activate_animation != null) {
                preloadImage(ImageLocation.getForDocument(reaction.activate_animation), FileLoader.PRIORITY_LOW);
            }
            if (reaction.appear_animation != null) {
                preloadImage(ImageLocation.getForDocument(reaction.appear_animation), FileLoader.PRIORITY_LOW);
            }
        }

        for (int i = 0; i < N; i++) {
            TLRPC.TL_availableReaction reaction = arrayList.get(i);
            if (reaction != null && reaction.effect_animation != null) {
                preloadImage(ImageLocation.getForDocument(reaction.effect_animation), FileLoader.PRIORITY_LOW);
            }
        }
    }""",
        "MediaDataController.java null-guard preloadDefaultReactions",
        superseded_marker="// colgram-cg68-skip-reaction-effect-saver",
    )
    eol_patch_fn(
        media_dc,
        """        for (int i = 0; i < N; i++) {
            TLRPC.TL_availableReaction reaction = arrayList.get(i);
            if (reaction != null && reaction.effect_animation != null) {
                preloadImage(ImageLocation.getForDocument(reaction.effect_animation), FileLoader.PRIORITY_LOW);
            }
        }""",
        """        for (int i = 0; i < N; i++) {
            TLRPC.TL_availableReaction reaction = arrayList.get(i);
            // colgram-cg68-skip-reaction-effect-saver
            if (reaction != null && reaction.effect_animation != null
                    && !org.colgram.core.ColgramTrafficSaver.isStrictDataSaverActive(ApplicationLoader.applicationContext)) {
                preloadImage(ImageLocation.getForDocument(reaction.effect_animation), FileLoader.PRIORITY_LOW);
            }
        }""",
        "MediaDataController.java skip optional reaction effect_animation in strict Data Saver (CG68)",
    )
    eol_patch_fn(
        media_dc,
        """                if (reactionsFinal != null) {
                    getMessagesStorage().getDatabase().executeFast("DELETE FROM reactions").stepThis().dispose();""",
        """                if (reactionsFinal != null) {
                    for (int a = 0; a < reactionsFinal.size(); a++) {
                        TLRPC.TL_availableReaction item = reactionsFinal.get(a);
                        if (item == null || item.static_icon == null) {
                            return;
                        }
                    }
                    getMessagesStorage().getDatabase().executeFast("DELETE FROM reactions").stepThis().dispose();""",
        "MediaDataController.java guard putReactionsToCache against null-doc wipe",
    )

    # 6. ReactionsLayoutInBubble.java: render emoji fallback drawable when reaction icons are null.
    reactions_bubble = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "Components",
        "Reactions",
        "ReactionsLayoutInBubble.java",
    )
    eol_patch_fn(
        reactions_bubble,
        """                } else if (visibleReaction.emojicon != null) {
                    TLRPC.TL_availableReaction r = MediaDataController.getInstance(currentAccount).getReactionsMap().get(visibleReaction.emojicon);
                    if (r != null) {
                        //imageReceiver.setImage(ImageLocation.getForDocument(r.static_icon), "40_40", svgThumb, "webp", r, 1);
                        SvgHelper.SvgDrawable svgThumb = DocumentObject.getSvgThumb(r.static_icon, Theme.key_windowBackgroundGray, 1.0f);
                        imageReceiver.setImage(ImageLocation.getForDocument(r.center_icon), "40_40_lastreactframe", svgThumb, "webp", r, 1);
                    }""",
        """                } else if (visibleReaction.emojicon != null) {
                    TLRPC.TL_availableReaction r = MediaDataController.getInstance(currentAccount).getReactionsMap().get(visibleReaction.emojicon);
                    if (r != null && (r.center_icon != null || r.static_icon != null)) {
                        TLRPC.Document primaryDoc = r.center_icon != null ? r.center_icon : r.static_icon;
                        SvgHelper.SvgDrawable svgThumb = r.static_icon != null
                                ? DocumentObject.getSvgThumb(r.static_icon, Theme.key_windowBackgroundGray, 1.0f) : null;
                        imageReceiver.setImage(ImageLocation.getForDocument(primaryDoc), "40_40_lastreactframe", svgThumb, "webp", r, 1);
                    } else {
                        Drawable emojiDrawable = Emoji.getEmojiDrawable(visibleReaction.emojicon);
                        if (emojiDrawable != null) {
                            imageReceiver.setImageBitmap(emojiDrawable);
                        }
                    }""",
        "ReactionsLayoutInBubble.java fallback to Emoji.getEmojiDrawable",
    )
    eol_patch_fn(
        reactions_bubble,
        """            TLRPC.TL_availableReaction r = MediaDataController.getInstance(currentAccount).getReactionsMap().get(reaction.emojicon);
            if (r != null) {
                imageReceiver.setImage(ImageLocation.getForDocument(r.center_icon), "40_40_nolimit", null, "tgs", r, 1);
            }""",
        """            TLRPC.TL_availableReaction r = MediaDataController.getInstance(currentAccount).getReactionsMap().get(reaction.emojicon);
            if (r != null && (r.center_icon != null || r.static_icon != null)) {
                TLRPC.Document animDoc = r.center_icon != null ? r.center_icon : r.static_icon;
                imageReceiver.setImage(ImageLocation.getForDocument(animDoc), "40_40_nolimit", null, "tgs", r, 1);
            }""",
        "ReactionsLayoutInBubble.java null-guard animateReaction",
    )

    # 7. FileLoadOperation.java: 32KB chunks for small/avatar/thumb, safe request caps (4/6/6),
    #    OFFSET_INVALID / LIMIT_INVALID accounting fix, and CDN DC 203 bypass fallback.
    file_load_op = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "FileLoadOperation.java"
    )
    _flo_norm_cur = ""
    if os.path.isfile(file_load_op):
        with open(file_load_op, "r", encoding="utf-8", errors="ignore") as _flo_f:
            _flo_norm_cur = _flo_f.read().replace("\r\n", "\n")
    _flo_cg47_superseded = (
        (
            "// colgram-cg47-smart-cell-chunk-gate",
            "int colgramCellReqs = colgramFastCellStream ? 6 : (colgramSmartOrUltra ? 2 : 3);",
        )
        if (
            "if (isSmallOrThumbOrAvatar)" in _flo_norm_cur
            and (
                "// colgram-cg47-smart-cell-chunk-gate" in _flo_norm_cur
                or (
                    "int colgramCellReqs = colgramFastCellStream ? 6 : (colgramSmartOrUltra ? 2 : 3);" in _flo_norm_cur
                    and "} else if (experimental && !forceSmallChunk && ApplicationLoader.isConnectedToWiFi()) {" in _flo_norm_cur
                )
            )
        )
        else ""
    )
    _flo_134_hol_repl = """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();
        boolean colgramIsLargeStream = !isSmallOrThumbOrAvatar && totalBytesCount > 1024L * 1024L;
        boolean experimental = preloadPrefixSize > 0 || MessagesController.getInstance(currentAccount).config.getfileExperimentalParams.get();
        boolean bigOrStory = isStory || totalBytesCount >= bigFileSizeFrom;
        if (boost && !forceSmallChunk) {
            if (isSmallOrThumbOrAvatar) {
                downloadChunkSize = 1024 * 32;
                downloadChunkSizeBig = 1024 * 128;
                maxDownloadRequests = 2;
                maxDownloadRequestsBig = 2;
                maxDownloadRequestsAnimation = 2;
            } else if (colgramWifi) {
                downloadChunkSize = 1024 * 128;
                downloadChunkSizeBig = colgramIsLargeStream ? 1024 * 512 : 1024 * 128;
                maxDownloadRequests = colgramIsLargeStream ? 6 : 4;
                maxDownloadRequestsBig = colgramIsLargeStream ? 6 : 4;
                maxDownloadRequestsAnimation = colgramIsLargeStream ? 6 : 4;
            } else {
                boolean colgramSmartOrUltra = org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ApplicationLoader.applicationContext);
                boolean colgramFastCellStream = colgramIsLargeStream && !ApplicationLoader.isConnectionSlow()
                        && priority > FileLoader.PRIORITY_LOW && !colgramSmartOrUltra;
                downloadChunkSize = 1024 * 64;
                downloadChunkSizeBig = colgramFastCellStream ? 1024 * 256 : 1024 * 128;
                int colgramCellReqs = colgramFastCellStream ? 6 : (colgramSmartOrUltra ? 2 : 3);
                maxDownloadRequests = colgramCellReqs;
                maxDownloadRequestsBig = colgramCellReqs;
                maxDownloadRequestsAnimation = colgramCellReqs;
            }
        } else if (experimental && !forceSmallChunk && ApplicationLoader.isConnectedToWiFi()) {
            downloadChunkSize = 1024 * 32;
            downloadChunkSizeBig = 1024 * 512;
            maxDownloadRequests = 8;
            maxDownloadRequestsBig = 8;"""
    _flo_134_anchors = [
        """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();
        boolean colgramIsLargeStream = !isSmallOrThumbOrAvatar && totalBytesCount > 1024L * 1024L;
        boolean experimental = preloadPrefixSize > 0 || MessagesController.getInstance(currentAccount).config.getfileExperimentalParams.get();
        boolean bigOrStory = isStory || totalBytesCount >= bigFileSizeFrom;
        if (((experimental && ApplicationLoader.isConnectedToWiFi()) || (boost && bigOrStory)) && !forceSmallChunk) {
            downloadChunkSizeBig = 1024 * 512;
            maxDownloadRequests = boost ? 6 : 8;
            maxDownloadRequestsBig = boost ? 6 : 8;
            if (boost) {
                maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);
            }
        } else if (boost && !forceSmallChunk) {
            downloadChunkSizeBig = 1024 * 128;
            maxDownloadRequests = 6;
            maxDownloadRequestsBig = 6;
            maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);""",
        """        boolean experimental = preloadPrefixSize > 0 || MessagesController.getInstance(currentAccount).config.getfileExperimentalParams.get();
        boolean bigOrStory = isStory || totalBytesCount >= bigFileSizeFrom;
        if (((experimental && ApplicationLoader.isConnectedToWiFi()) || (boost && bigOrStory)) && !forceSmallChunk) {
            downloadChunkSizeBig = 1024 * 512;
            maxDownloadRequests = boost ? 6 : 8;
            maxDownloadRequestsBig = boost ? 6 : 8;
            if (boost) {
                maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);
            }
        } else if (boost && !forceSmallChunk) {
            downloadChunkSizeBig = 1024 * 128;
            maxDownloadRequests = 6;
            maxDownloadRequestsBig = 6;
            maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);""",
        """        boolean experimental = preloadPrefixSize > 0 || MessagesController.getInstance(currentAccount).config.getfileExperimentalParams.get();
        boolean bigOrStory = isStory || totalBytesCount >= bigFileSizeFrom;
        if ((experimental || (boost && bigOrStory)) && !forceSmallChunk) {
            downloadChunkSizeBig = 1024 * 512;
            maxDownloadRequests = boost ? 6 : 8;
            maxDownloadRequestsBig = boost ? 6 : 8;
            if (boost) {
                maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);
            }
        } else if (boost && !forceSmallChunk) {
            downloadChunkSizeBig = 1024 * 128;
            maxDownloadRequests = 6;
            maxDownloadRequestsBig = 6;
            maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);""",
    ]
    if "if (isSmallOrThumbOrAvatar)" not in _flo_norm_cur and any(a in _flo_norm_cur for a in _flo_134_anchors):
        _patch_eol_variants(
            eol_patch_fn,
            file_load_op,
            _flo_134_anchors,
            _flo_134_hol_repl,
            "FileLoadOperation.java HOL-safe tiered depth (small/avatar/thumb 2x32KB, active >1MB streams 6, other 3/4)",
        )
    else:
        _patch_eol_variants(
            eol_patch_fn,
            file_load_op,
            [
                """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        if (boost && !forceSmallChunk) {
            downloadChunkSize = isSmallOrThumbOrAvatar ? 1024 * 32 : 1024 * 128;
            downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
            maxDownloadRequests = 4;
            maxDownloadRequestsBig = 6;
            maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);""",
                """        boolean isAvatarOrSmall = location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || (totalBytesCount > 0 && totalBytesCount <= 256 * 1024);
        if (boost && !forceSmallChunk) {
            downloadChunkSize = (isAvatarOrSmall && (totalBytesCount <= 0 || totalBytesCount > 64 * 1024))
                    || totalBytesCount >= 256 * 1024 ? 1024 * 128 : 1024 * 64;
            downloadChunkSizeBig = 1024 * 512;
            maxDownloadRequests = 12;
            maxDownloadRequestsBig = 12;
            maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 12);""",
                """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        if (boost && !forceSmallChunk) {
            downloadChunkSize = isSmallOrThumbOrAvatar ? (totalBytesCount >= 1024 * 32 ? 1024 * 64 : 1024 * 32) : 1024 * 128;
            downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
            maxDownloadRequests = 4;
            maxDownloadRequestsBig = 4;
            maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);""",
                """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        if (boost && !forceSmallChunk) {
            downloadChunkSize = isSmallOrThumbOrAvatar ? (totalBytesCount >= 1024 * 32 ? 1024 * 64 : 1024 * 32) : 1024 * 128;
            downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
            maxDownloadRequests = 6;
            maxDownloadRequestsBig = 6;
            maxDownloadRequestsAnimation = Math.max(maxDownloadRequestsAnimation, 6);""",
                """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        if (boost && !forceSmallChunk) {
            downloadChunkSize = isSmallOrThumbOrAvatar ? (totalBytesCount >= 1024 * 128 ? 1024 * 64 : 1024 * 32) : 1024 * 128;
            downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
            maxDownloadRequests = 4;
            maxDownloadRequestsBig = 4;
            maxDownloadRequestsAnimation = 4;""",
                """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        if (boost && !forceSmallChunk) {
            downloadChunkSize = isSmallOrThumbOrAvatar
                    ? (totalBytesCount > 64 * 1024 ? 1024 * 128 : 1024 * 64)
                    : 1024 * 128;
            downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
            maxDownloadRequests = 8;
            maxDownloadRequestsBig = 8;
            maxDownloadRequestsAnimation = 8;""",
                """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();
        if (boost && !forceSmallChunk) {
            if (colgramWifi) {
                downloadChunkSize = isSmallOrThumbOrAvatar
                        ? (totalBytesCount > 64 * 1024 ? 1024 * 128 : 1024 * 64)
                        : 1024 * 128;
                downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
                maxDownloadRequests = 8;
                maxDownloadRequestsBig = 8;
                maxDownloadRequestsAnimation = 8;
            } else {
                downloadChunkSize = isSmallOrThumbOrAvatar
                        ? (totalBytesCount > 64 * 1024 ? 1024 * 64 : 1024 * 32)
                        : 1024 * 64;
                downloadChunkSizeBig = 1024 * 128;
                maxDownloadRequests = isSmallOrThumbOrAvatar ? 2 : 3;
                maxDownloadRequestsBig = 4;
                maxDownloadRequestsAnimation = 4;
            }""",
                """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();
        if (boost && !forceSmallChunk) {
            if (colgramWifi) {
                downloadChunkSize = isSmallOrThumbOrAvatar
                        ? (totalBytesCount > 64 * 1024 ? 1024 * 128 : 1024 * 64)
                        : 1024 * 128;
                downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 512 : 1024 * 128;
                maxDownloadRequests = 8;
                maxDownloadRequestsBig = 8;
                maxDownloadRequestsAnimation = 8;
            } else {
                downloadChunkSize = isSmallOrThumbOrAvatar
                        ? (totalBytesCount > 64 * 1024 ? 1024 * 64 : 1024 * 32)
                        : 1024 * 64;
                downloadChunkSizeBig = 1024 * 128;
                maxDownloadRequests = 6;
                maxDownloadRequestsBig = 6;
                maxDownloadRequestsAnimation = 6;
            }""",
            ],
            """        boolean isSmallOrThumbOrAvatar = !allowDisordererFileSave
                || location instanceof TLRPC.TL_inputPeerPhotoFileLocation
                || location instanceof TLRPC.TL_inputStickerSetThumb
                || location instanceof TLRPC.TL_inputPhotoFileLocation
                || totalBytesCount <= 0
                || totalBytesCount < 256 * 1024;
        boolean colgramWifi = ApplicationLoader.isConnectedToWiFi();
        boolean colgramIsLargeStream = !isSmallOrThumbOrAvatar && totalBytesCount > 1024L * 1024L;
        if (boost && !forceSmallChunk) {
            if (isSmallOrThumbOrAvatar) {
                downloadChunkSize = 1024 * 32;
                downloadChunkSizeBig = 1024 * 128;
                maxDownloadRequests = 2;
                maxDownloadRequestsBig = 2;
                maxDownloadRequestsAnimation = 2;
            } else if (colgramWifi) {
                downloadChunkSize = 1024 * 128;
                downloadChunkSizeBig = colgramIsLargeStream ? 1024 * 512 : 1024 * 128;
                maxDownloadRequests = colgramIsLargeStream ? 6 : 4;
                maxDownloadRequestsBig = colgramIsLargeStream ? 6 : 4;
                maxDownloadRequestsAnimation = colgramIsLargeStream ? 6 : 4;
            } else {
                boolean colgramSmartOrUltra = org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ApplicationLoader.applicationContext);
                boolean colgramFastCellStream = colgramIsLargeStream && !ApplicationLoader.isConnectionSlow()
                        && priority > FileLoader.PRIORITY_LOW && !colgramSmartOrUltra;
                downloadChunkSize = 1024 * 64;
                downloadChunkSizeBig = colgramFastCellStream ? 1024 * 256 : 1024 * 128;
                int colgramCellReqs = colgramFastCellStream ? 6 : (colgramSmartOrUltra ? 2 : 3);
                maxDownloadRequests = colgramCellReqs;
                maxDownloadRequestsBig = colgramCellReqs;
                maxDownloadRequestsAnimation = colgramCellReqs;
            }""",
            "FileLoadOperation.java HOL-safe tiered depth (small/avatar/thumb 2x32KB, active >1MB streams 6, other 3/4)",
            superseded_marker=_flo_cg47_superseded,
        )
    if "if (isStory) {" in _flo_norm_cur:
        _patch_eol_variants(
            eol_patch_fn,
            file_load_op,
            [
                """        if (isStory) {
            // On slow connections the first part of a visible story arrives sooner when parts are small.
            downloadChunkSizeBig = 1024 * 128;
            maxDownloadRequestsBig = 8;
        }"""
            ],
            """        if (isStory && !isSmallOrThumbOrAvatar && colgramWifi) {
            // On slow connections the first part of a visible story arrives sooner when parts are small.
            downloadChunkSizeBig = 1024 * 128;
            maxDownloadRequestsBig = 8;
        }""",
            "FileLoadOperation.java keep isStory 8-request override off small/cellular ops (CG72)",
        )
    eol_patch_fn(
        file_load_op,
        """                removePart(notRequestedBytesRanges, requestInfo.offset, requestInfo.offset + requestInfo.chunkSize);
                if (!forceSmallChunk) {""",
        """                removePart(notRequestedBytesRanges, requestInfo.offset, requestInfo.offset + requestInfo.chunkSize);
                if (notRequestedBytesRanges == null) {
                    requestedBytesCount = Math.max(downloadedBytes, requestedBytesCount - requestInfo.chunkSize);
                }
                if (!forceSmallChunk) {""",
        "FileLoadOperation.java LIMIT_INVALID requestedBytesCount fix",
    )
    _patch_eol_variants(
        eol_patch_fn,
        file_load_op,
        [
            """            } else if (error.text.contains("OFFSET_INVALID")) {
                if (downloadedBytes % currentDownloadChunkSize == 0) {""",
            """            } else if (error.text.contains("OFFSET_INVALID")) {
                if (downloadedBytes % currentDownloadChunkSize == 0 && canFinishAt(requestInfo)) {""",
        ],
        """            } else if (error.text.contains("OFFSET_INVALID")) {
                if (downloadedBytes > 0 && downloadedBytes % currentDownloadChunkSize == 0 && canFinishAt(requestInfo)) {"""
        if "canFinishAt(requestInfo)" in (open(file_load_op, "r", encoding="utf-8", errors="ignore").read() if os.path.isfile(file_load_op) else "")
        else """            } else if (error.text.contains("OFFSET_INVALID")) {
                if (downloadedBytes > 0 && downloadedBytes % currentDownloadChunkSize == 0) {""",
        "FileLoadOperation.java OFFSET_INVALID 0-byte download guard",
    )
    _patch_eol_variants(
        eol_patch_fn,
        file_load_op,
        [
            """    private boolean isCdn;
    private byte[] cdnIv;""",
        ],
        """    private static volatile long colgramCdnFailedUntilMs;
    private static volatile int colgramCdnFailedNetType = -1;

    private static boolean colgramIsCdnAllowed() {
        long until = colgramCdnFailedUntilMs;
        if (until <= 0L) {
            return true;
        }
        int netType = ApplicationLoader.getAutodownloadNetworkType();
        if (colgramCdnFailedNetType != netType) {
            colgramCdnFailedUntilMs = 0L;
            colgramCdnFailedNetType = -1;
            return true;
        }
        return android.os.SystemClock.elapsedRealtime() >= until;
    }

    private static void colgramMarkCdnFailedOnCurrentNetwork() {
        colgramCdnFailedNetType = ApplicationLoader.getAutodownloadNetworkType();
        colgramCdnFailedUntilMs = android.os.SystemClock.elapsedRealtime() + 180_000L;
    }

    private boolean isCdn;
    private byte[] cdnIv;""",
        "FileLoadOperation.java per-network CDN DC 203 fallback-on-error tracker",
        superseded_marker="// COLGRAM_CG34_CDN_WSS_GATE = 1",
    )
    _patch_eol_variants(
        eol_patch_fn,
        file_load_op,
        [
            """                    req.cdn_supported = !org.colgram.core.ColgramDpiBypass.isBound();""",
            """                    req.cdn_supported = !(org.colgram.core.ColgramDpiBypass.isBound()
                            && org.colgram.core.ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork());""",
            """                    req.cdn_supported = true;""",
            """                    req.cdn_supported = !isPreloadVideoOperation;""",
        ],
        """                    req.cdn_supported = !isPreloadVideoOperation && colgramIsCdnAllowed();""",
        "FileLoadOperation.java enable CDN DC 203 with fallback-on-error instead of unconditional disable",
    )
    _patch_eol_variants(
        eol_patch_fn,
        file_load_op,
        [
            """                    } else if (request instanceof TLRPC.TL_upload_getCdnFile) {
                        if (error.text.equals("FILE_TOKEN_INVALID")) {
                            isCdn = false;
                            clearOperation(requestInfo, false, false);
                            startDownloadRequest(connectionType);
                            return;
                        }
                    }""",
            """                    } else if (request instanceof TLRPC.TL_upload_getCdnFile) {
                        if (error.code < 0 || error.text.equals("FILE_TOKEN_INVALID")
                                || error.text.equals("REQUEST_TOKEN_INVALID")
                                || error.text.startsWith("CDN_")) {
                            isCdn = false;
                            clearOperation(requestInfo, false, false);
                            startDownloadRequest(connectionType);
                            return;
                        }
                    }""",
        ],
        """                    } else if (request instanceof TLRPC.TL_upload_getCdnFile) {
                        if (error.code < 0 || "FILE_TOKEN_INVALID".equals(error.text)
                                || "REQUEST_TOKEN_INVALID".equals(error.text)
                                || (error.text != null && error.text.startsWith("CDN_"))) {
                            if (error.code < 0 || (error.text != null && error.text.startsWith("CDN_"))) {
                                colgramMarkCdnFailedOnCurrentNetwork();
                            }
                            isCdn = false;
                            clearOperation(requestInfo, false, false);
                            startDownloadRequest(connectionType);
                            return;
                        }
                    }""",
        "FileLoadOperation.java CDN getCdnFile fallback to origin DC with network cooldown",
    )
    _patch_eol_variants(
        eol_patch_fn,
        file_load_op,
        [
            """                            } else if (error1 != null) {
                                if (error1.text.equals("FILE_TOKEN_INVALID") || error1.text.equals("REQUEST_TOKEN_INVALID")) {
                                    isCdn = false;
                                    clearOperation(requestInfo, false, false);
                                    startDownloadRequest(connectionType);
                                } else {""",
            """                            } else if (error1 != null) {
                                if (error1.code < 0 || error1.text.equals("FILE_TOKEN_INVALID")
                                        || error1.text.equals("REQUEST_TOKEN_INVALID")
                                        || error1.text.startsWith("CDN_")) {
                                    isCdn = false;
                                    clearOperation(requestInfo, false, false);
                                    startDownloadRequest(connectionType);
                                } else {""",
        ],
        """                            } else if (error1 != null) {
                                if (error1.code < 0 || "FILE_TOKEN_INVALID".equals(error1.text)
                                        || "REQUEST_TOKEN_INVALID".equals(error1.text)
                                        || (error1.text != null && error1.text.startsWith("CDN_"))) {
                                    if (error1.code < 0 || (error1.text != null && error1.text.startsWith("CDN_"))) {
                                        colgramMarkCdnFailedOnCurrentNetwork();
                                    }
                                    isCdn = false;
                                    clearOperation(requestInfo, false, false);
                                    startDownloadRequest(connectionType);
                                } else {""",
        "FileLoadOperation.java CDN reupload fallback to origin DC with network cooldown",
    )

    # 8. FileLoader.java: stop blanket priority = PRIORITY_HIGH and gate setForceRequest(true) on PRIORITY_VALUE_NORMAL_UP.
    file_loader = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "FileLoader.java"
    )
    _fl_prio_src = ""
    if os.path.isfile(file_loader):
        with open(file_loader, "r", encoding="utf-8", errors="replace") as _fl_f:
            _fl_prio_src = _fl_f.read()
    if "isAvatarOrSmallImage" in _fl_prio_src:
        eol_patch_fn(
            file_loader,
            """        FileLoadOperation operation = loadOperationPaths.get(finalFileName);

        if (priority != PRIORITY_STREAM && priority != PRIORITY_LOW) {
            boolean isAvatarOrSmallImage = parentObject instanceof TLRPC.User
                    || parentObject instanceof TLRPC.UserFull
                    || parentObject instanceof TLRPC.Chat
                    || parentObject instanceof TLRPC.ChatFull
                    || parentObject instanceof TLRPC.Dialog
                    || (imageLocation != null && (imageLocation.photoPeer != null || imageLocation.thumbSize != null || imageLocation.stickerSet != null))
                    || (location != null && cacheType != 10 && locationSize <= 256 * 1024);
            if (isAvatarOrSmallImage && priority < PRIORITY_HIGH) {
                priority = PRIORITY_HIGH;
            }
        }
        priority = getPriorityValue(priority);""",
            """        FileLoadOperation operation = loadOperationPaths.get(finalFileName);

        priority = getPriorityValue(priority);""",
            "FileLoader.java stop blanket PRIORITY_HIGH",
        )
    _patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            """        if (operation != null) {
            if (cacheType != 10 && operation.isPreloadVideoOperation()) {
                operation.setIsPreloadVideoOperation(false);
            }
            if (priority >= FileLoaderPriorityQueue.PRIORITY_VALUE_NORMAL_UP) {
                operation.setForceRequest(true);
            }""",
            """        if (operation != null) {
            if (cacheType != 10 && operation.isPreloadVideoOperation()) {
                operation.setIsPreloadVideoOperation(false);
            }
            operation.setForceRequest(priority > 0);""",
        ],
        """        if (operation != null) {
            if (cacheType != 10 && operation.isPreloadVideoOperation()) {
                operation.setIsPreloadVideoOperation(false);
            }
            if (priority >= FileLoaderPriorityQueue.PRIORITY_VALUE_MAX) {
                operation.setForceRequest(true);
            }""",
        "FileLoader.java gate queued setForceRequest strictly on PRIORITY_VALUE_MAX (avatars/emojis only)",
    )
    _patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            """        loadOperationPaths.put(finalFileName, operation);
        operation.setPriority(priority);
        if (priority >= FileLoaderPriorityQueue.PRIORITY_VALUE_NORMAL_UP) {
            operation.setForceRequest(true);
        }
        if (stream == null) {""",
            """        loadOperationPaths.put(finalFileName, operation);
        operation.setPriority(priority);
        if (stream == null) {""",
        ],
        """        loadOperationPaths.put(finalFileName, operation);
        operation.setPriority(priority);
        if (priority >= FileLoaderPriorityQueue.PRIORITY_VALUE_MAX) {
            operation.setForceRequest(true);
        }
        if (stream == null) {""",
        "FileLoader.java gate new setForceRequest(true) strictly on PRIORITY_VALUE_MAX (avatars/emojis only)",
    )
    _patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            "        if (operation.totalBytesCount > 2 * 1024 * 1024 || isStory) {",
            "        if (operation.totalBytesCount > 20 * 1024 * 1024 || isStory) {",
        ],
        "        long colgramLargeQueueThreshold = ApplicationLoader.isConnectedToWiFi() ? (2L * 1024L * 1024L) : (20L * 1024L * 1024L);\n"
        "        if (operation.totalBytesCount > colgramLargeQueueThreshold || isStory) {",
        "FileLoader.java keep largeFilesQueue threshold at 20MB on cellular and 2MB on Wi-Fi",
    )
    _patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            "        loaderQueue.checkLoadingOperations(operation.isStory && priority >= FileLoaderPriorityQueue.PRIORITY_VALUE_MAX);",
        ],
        "        loaderQueue.checkLoadingOperations((operation.isStory || loaderQueue.type == FileLoaderPriorityQueue.TYPE_SMALL) && priority >= FileLoaderPriorityQueue.PRIORITY_VALUE_MAX);",
        "FileLoader.java dispatch PRIORITY_HIGH smallFilesQueue ops immediately without 8ms delay",
    )

    # 9. FileLoaderPriorityQueue.java: add PRIORITY_VALUE_NORMAL_UP, 0ms small-queue delay, raised boosted cap (4/16, 12 cellular/throttled).
    prio_queue = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "FileLoaderPriorityQueue.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        prio_queue,
        [
            """    public final static int PRIORITY_VALUE_MAX = (1 << 20);
    public final static int PRIORITY_VALUE_NORMAL = (1 << 16);
    public final static int PRIORITY_VALUE_LOW = 0;""",
        ],
        """    public final static int PRIORITY_VALUE_MAX = (1 << 20);
    public final static int PRIORITY_VALUE_NORMAL = (1 << 16);
    public final static int PRIORITY_VALUE_NORMAL_UP = PRIORITY_VALUE_NORMAL + 1;
    public final static int PRIORITY_VALUE_LOW = 0;""",
        "FileLoaderPriorityQueue.java define PRIORITY_VALUE_NORMAL_UP",
        superseded_marker="PRIORITY_VALUE_AVATAR",
    )
    _patch_eol_variants(
        eol_patch_fn,
        prio_queue,
        [
            """        long checkDelayMs = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()
                ? (type == TYPE_SMALL ? 0 : 8)
                : 20;
        workerQueue.postRunnable(checkOperationsRunnable, checkDelayMs);""",
            """        long checkDelayMs = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled() ? 8 : 20;
        workerQueue.postRunnable(checkOperationsRunnable, checkDelayMs);""",
            """        long checkDelayMs = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled() ? 1 : 20;
        workerQueue.postRunnable(checkOperationsRunnable, checkDelayMs);""",
            """        workerQueue.postRunnable(checkOperationsRunnable, 20);""",
        ],
        """        long checkDelayMs = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()
                ? (ApplicationLoader.isConnectedToWiFi() ? 10 : 16)
                : 20;
        workerQueue.postRunnable(checkOperationsRunnable, checkDelayMs);""",
        "FileLoaderPriorityQueue.java restore scroll-coalescing checkDelayMs (16ms cellular, 10ms Wi-Fi)",
    )
    _patch_eol_variants(
        eol_patch_fn,
        prio_queue,
        [
            """        if (org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()) {
            max = Math.max(max, type == TYPE_LARGE ? 4 : 6);
        }""",
            """            boolean colgramThrottleSmall = org.colgram.core.ColgramDpiBypass.isCellularNetwork()
                    || org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);
            max = Math.max(max, type == TYPE_LARGE ? 4 : (colgramThrottleSmall ? 12 : 16));""",
            "            max = Math.max(max, type == TYPE_LARGE ? 3 : 6);",
            "            max = Math.max(max, type == TYPE_LARGE ? 3 : 12);",
            "            max = Math.max(max, type == TYPE_LARGE ? 8 : 24);",
            """            boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()
                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);
            max = Math.max(max, colgramWifiQueue
                    ? (type == TYPE_LARGE ? 3 : 6)
                    : (type == TYPE_LARGE ? 2 : 4));""",
            """            boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()
                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);
            max = Math.max(max, colgramWifiQueue
                    ? (type == TYPE_LARGE ? 4 : 8)
                    : (type == TYPE_LARGE ? 4 : 8));""",
        ],
        """        if (org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()) {
            boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()
                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(ApplicationLoader.applicationContext);
            max = Math.max(max, colgramWifiQueue
                    ? (type == TYPE_LARGE ? 4 : 8)
                    : (type == TYPE_LARGE ? 2 : 4));
        }""",
        "FileLoaderPriorityQueue.java balanced concurrency (CG47: Wi-Fi 4/8, cellular 2/4)",
        superseded_marker="boolean colgramWifiQueue = ApplicationLoader.isConnectedToWiFi()",
    )

    # 10. ImageLoader.java: cacheOutQueue/cacheThumbOutQueue threads (3/2) + dedicated Lottie queue.
    image_loader = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "ImageLoader.java"
    )
    if os.path.exists(image_loader):
        with open(image_loader, "r", encoding="utf-8", errors="ignore") as _il_f:
            _il_src = _il_f.read()
        if "int[] fitzModifier, boolean isSingleChannel" in _il_src:
            eol_patch_fn(
                image_loader,
                "            int[] fitzModifier, boolean isSingleChannel) {",
                "            int fitzModifier, boolean isSingleChannel) {",
                "ImageLoader.java upgrade fitzModifier parameter type",
            )
    _patch_eol_variants(
        eol_patch_fn,
        image_loader,
        [
            """    private DispatchQueuePriority cacheOutQueue = new DispatchQueuePriority("cacheOutQueue", 3);
    private DispatchQueuePriority cacheThumbOutQueue = new DispatchQueuePriority("cacheThumbOutQueue", 2);
    private DispatchQueuePriority colgramLottieOutQueue = new DispatchQueuePriority("colgramLottieOutQueue", 1);
    private static final Object[] colgramLottiePrecacheLocks = colgramCreatePrecacheLocks(8);

    private static Object[] colgramCreatePrecacheLocks(int count) {
        Object[] locks = new Object[count];
        for (int i = 0; i < count; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private static Object colgramLottiePrecacheLockFor(File file) {
        if (file == null) return colgramLottiePrecacheLocks[0];
        int h = file.getAbsolutePath().hashCode();
        return colgramLottiePrecacheLocks[(h & 0x7fffffff) % colgramLottiePrecacheLocks.length];
    }

    private static RLottieDrawable colgramCreateRLottieDrawable(
            File file, boolean compressed, int w, int h,
            BitmapsCache.CacheOptions cacheOptions, boolean limitFps,
            int fitzModifier, boolean isSingleChannel) {
        String json = compressed ? decompressGzip(file) : null;
        if (cacheOptions != null) {
            final Object colgramLottiePrecacheLock = colgramLottiePrecacheLockFor(file);
            synchronized (colgramLottiePrecacheLock) {
                return new RLottieDrawable(file, json, w, h, cacheOptions, limitFps, null, fitzModifier, isSingleChannel);
            }
        }
        return new RLottieDrawable(file, json, w, h, null, limitFps, null, fitzModifier, isSingleChannel);
    }""",
            """    private DispatchQueuePriority cacheOutQueue = new DispatchQueuePriority("cacheOutQueue", 2);
    private DispatchQueuePriority cacheThumbOutQueue = new DispatchQueuePriority("cacheThumbOutQueue", 1);
    private DispatchQueuePriority colgramLottieOutQueue = new DispatchQueuePriority("colgramLottieOutQueue", 1);
    private static final Object[] colgramLottiePrecacheLocks = colgramCreatePrecacheLocks(8);

    private static Object[] colgramCreatePrecacheLocks(int count) {
        Object[] locks = new Object[count];
        for (int i = 0; i < count; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private static Object colgramLottiePrecacheLockFor(File file) {
        if (file == null) return colgramLottiePrecacheLocks[0];
        int h = file.getAbsolutePath().hashCode();
        return colgramLottiePrecacheLocks[(h & 0x7fffffff) % colgramLottiePrecacheLocks.length];
    }

    private static RLottieDrawable colgramCreateRLottieDrawable(
            File file, boolean compressed, int w, int h,
            BitmapsCache.CacheOptions cacheOptions, boolean limitFps,
            int fitzModifier, boolean isSingleChannel) {
        String json = compressed ? decompressGzip(file) : null;
        if (cacheOptions != null) {
            final Object colgramLottiePrecacheLock = colgramLottiePrecacheLockFor(file);
            synchronized (colgramLottiePrecacheLock) {
                return new RLottieDrawable(file, json, w, h, cacheOptions, limitFps, null, fitzModifier, isSingleChannel);
            }
        }
        return new RLottieDrawable(file, json, w, h, null, limitFps, null, fitzModifier, isSingleChannel);
    }""",
            """    private DispatchQueuePriority cacheOutQueue = new DispatchQueuePriority("cacheOutQueue", 3);
    private DispatchQueuePriority cacheThumbOutQueue = new DispatchQueuePriority("cacheThumbOutQueue", 2);
    private DispatchQueuePriority colgramLottieOutQueue = new DispatchQueuePriority("colgramLottieOutQueue", 1);
    private static final Object colgramLottiePrecacheLock = new Object();

    private static RLottieDrawable colgramCreateRLottieDrawable(
            File file, boolean compressed, int w, int h,
            BitmapsCache.CacheOptions cacheOptions, boolean limitFps,
            int fitzModifier, boolean isSingleChannel) {
        String json = compressed ? decompressGzip(file) : null;
        if (cacheOptions != null) {
            synchronized (colgramLottiePrecacheLock) {
                return new RLottieDrawable(file, json, w, h, cacheOptions, limitFps, null, fitzModifier, isSingleChannel);
            }
        }
        return new RLottieDrawable(file, json, w, h, null, limitFps, null, fitzModifier, isSingleChannel);
    }""",
            """    private DispatchQueuePriority cacheOutQueue = new DispatchQueuePriority("cacheOutQueue", 2);
    private DispatchQueuePriority cacheThumbOutQueue = new DispatchQueuePriority("cacheThumbOutQueue", 1);
    private static final Object colgramLottiePrecacheLock = new Object();

    private static RLottieDrawable colgramCreateRLottieDrawable(
            File file, boolean compressed, int w, int h,
            BitmapsCache.CacheOptions cacheOptions, boolean limitFps,
            int fitzModifier, boolean isSingleChannel) {
        String json = compressed ? decompressGzip(file) : null;
        if (cacheOptions != null) {
            synchronized (colgramLottiePrecacheLock) {
                return new RLottieDrawable(file, json, w, h, cacheOptions, limitFps, null, fitzModifier, isSingleChannel);
            }
        }
        return new RLottieDrawable(file, json, w, h, null, limitFps, null, fitzModifier, isSingleChannel);
    }""",
            """    private DispatchQueuePriority cacheOutQueue = new DispatchQueuePriority("cacheOutQueue", 4);
    private DispatchQueuePriority cacheThumbOutQueue = new DispatchQueuePriority("cacheThumbOutQueue", 2);
    private static final Object colgramLottiePrecacheLock = new Object();

    private static RLottieDrawable colgramCreateRLottieDrawable(
            File file, boolean compressed, int w, int h,
            BitmapsCache.CacheOptions cacheOptions, boolean limitFps,
            int fitzModifier, boolean isSingleChannel) {
        String json = compressed ? decompressGzip(file) : null;
        if (cacheOptions != null) {
            synchronized (colgramLottiePrecacheLock) {
                return new RLottieDrawable(file, json, w, h, cacheOptions, limitFps, null, fitzModifier, isSingleChannel);
            }
        }
        return new RLottieDrawable(file, json, w, h, null, limitFps, null, fitzModifier, isSingleChannel);
    }""",
            """    private DispatchQueuePriority cacheOutQueue = new DispatchQueuePriority("cacheOutQueue", 4);
    private DispatchQueuePriority cacheThumbOutQueue = new DispatchQueuePriority("cacheThumbOutQueue", 2);""",
            """    private DispatchQueuePriority cacheOutQueue = new DispatchQueuePriority("cacheOutQueue", 2);
    private DispatchQueuePriority cacheThumbOutQueue = new DispatchQueuePriority("cacheThumbOutQueue", 1);""",
            """    private DispatchQueuePriority cacheOutQueue = new DispatchQueuePriority("cacheOutQueue");
    private DispatchQueue2 cacheThumbOutQueue = new DispatchQueue2("cacheThumbOutQueue");""",
        ],
        """    private DispatchQueuePriority cacheOutQueue = new DispatchQueuePriority("cacheOutQueue", 3);
    private DispatchQueuePriority cacheThumbOutQueue = new DispatchQueuePriority("cacheThumbOutQueue", 2);
    private DispatchQueuePriority colgramLottieOutQueue = new DispatchQueuePriority("colgramLottieOutQueue", 2);
    private static final Object[] colgramLottiePrecacheLocks = colgramCreatePrecacheLocks(8);

    private static Object[] colgramCreatePrecacheLocks(int count) {
        Object[] locks = new Object[count];
        for (int i = 0; i < count; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private static Object colgramLottiePrecacheLockFor(File file) {
        if (file == null) return colgramLottiePrecacheLocks[0];
        int h = file.getAbsolutePath().hashCode();
        return colgramLottiePrecacheLocks[(h & 0x7fffffff) % colgramLottiePrecacheLocks.length];
    }

    private static RLottieDrawable colgramCreateRLottieDrawable(
            File file, boolean compressed, int w, int h,
            BitmapsCache.CacheOptions cacheOptions, boolean limitFps,
            int fitzModifier, boolean isSingleChannel) {
        String json = compressed ? decompressGzip(file) : null;
        if (cacheOptions != null) {
            final Object colgramLottiePrecacheLock = colgramLottiePrecacheLockFor(file);
            synchronized (colgramLottiePrecacheLock) {
                return new RLottieDrawable(file, json, w, h, cacheOptions, limitFps, null, fitzModifier, isSingleChannel);
            }
        }
        return new RLottieDrawable(file, json, w, h, null, limitFps, null, fitzModifier, isSingleChannel);
    }""",
        "ImageLoader.java boost decode threads (3/2/2) with striped per-path Lottie precache locks",
    )
    _patch_eol_variants(
        eol_patch_fn,
        image_loader,
        [
            "        while (currentHttpTasksCount < 12 && !httpTasks.isEmpty()) {",
            "        while (currentHttpTasksCount < 4 && !httpTasks.isEmpty()) {",
            "        int colgramHttpTaskCap = ApplicationLoader.isConnectedToWiFi() ? 8 : 4;\n"
            "        while (currentHttpTasksCount < colgramHttpTaskCap && !httpTasks.isEmpty()) {",
        ],
        "        int colgramHttpTaskCap = ApplicationLoader.isConnectedToWiFi() ? 10 : 6;\n"
        "        while (currentHttpTasksCount < colgramHttpTaskCap && !httpTasks.isEmpty()) {",
        "ImageLoader.java cap HTTP image tasks to 6 on cellular / 10 on Wi-Fi",
    )
    _patch_eol_variants(
        eol_patch_fn,
        image_loader,
        [
            "        while (currentArtworkTasksCount < 12 && !artworkTasks.isEmpty()) {",
            "        while (currentArtworkTasksCount < 4 && !artworkTasks.isEmpty()) {",
            "        int colgramArtworkTaskCap = ApplicationLoader.isConnectedToWiFi() ? 6 : 4;\n"
            "        while (currentArtworkTasksCount < colgramArtworkTaskCap && !artworkTasks.isEmpty()) {",
        ],
        "        int colgramArtworkTaskCap = ApplicationLoader.isConnectedToWiFi() ? 8 : 6;\n"
        "        while (currentArtworkTasksCount < colgramArtworkTaskCap && !artworkTasks.isEmpty()) {",
        "ImageLoader.java cap HTTP artwork tasks to 6 on cellular / 8 on Wi-Fi",
    )
    _patch_eol_variants(
        eol_patch_fn,
        image_loader,
        [
            "            while (currentHttpFileLoadTasksCount < 6 && !httpFileLoadTasks.isEmpty()) {",
            "            while (currentHttpFileLoadTasksCount < 2 && !httpFileLoadTasks.isEmpty()) {",
            "            int colgramHttpFileTaskCap = ApplicationLoader.isConnectedToWiFi() ? 4 : 2;\n"
            "            while (currentHttpFileLoadTasksCount < colgramHttpFileTaskCap && !httpFileLoadTasks.isEmpty()) {",
        ],
        "            int colgramHttpFileTaskCap = ApplicationLoader.isConnectedToWiFi() ? 6 : 4;\n"
        "            while (currentHttpFileLoadTasksCount < colgramHttpFileTaskCap && !httpFileLoadTasks.isEmpty()) {",
        "ImageLoader.java cap HTTP file load tasks to 4 on cellular / 6 on Wi-Fi",
    )
    _patch_eol_variants(
        eol_patch_fn,
        image_loader,
        ["""                                if (task.cacheImage.type == ImageReceiver.TYPE_THUMB) {
                                    cacheThumbOutQueue.postRunnable(task, task.cacheImage.priority);
                                } else {
                                    cacheOutQueue.postRunnable(task, task.cacheImage.priority);
                                }
                            }
                        });
                    }
                    long currentTime = SystemClock.elapsedRealtime();"""],
        """                                if (task.cacheImage.type == ImageReceiver.TYPE_THUMB) {
                                    cacheThumbOutQueue.postRunnable(task, task.cacheImage.priority);
                                } else if (task.cacheImage.imageType == FileLoader.IMAGE_TYPE_LOTTIE) {
                                    colgramLottieOutQueue.postRunnable(task, task.cacheImage.priority);
                                } else {
                                    cacheOutQueue.postRunnable(task, task.cacheImage.priority);
                                }
                            }
                        });
                    }
                    long currentTime = SystemClock.elapsedRealtime();""",
        "ImageLoader.java route Lottie load tasks onto dedicated colgramLottieOutQueue",
        superseded_marker="colgram-cg74-store-running-task-progress",
    )
    _patch_eol_variants(
        eol_patch_fn,
        image_loader,
        ["""                        if (thumb != 0) {
                            cacheThumbOutQueue.postRunnable(img.cacheTask, img.priority);
                        } else {
                            img.runningTask = cacheOutQueue.postRunnable(img.cacheTask, img.priority);
                        }"""],
        """                        if (thumb != 0) {
                            cacheThumbOutQueue.postRunnable(img.cacheTask, img.priority);
                        } else if (img.imageType == FileLoader.IMAGE_TYPE_LOTTIE) {
                            img.runningTask = colgramLottieOutQueue.postRunnable(img.cacheTask, img.priority);
                        } else {
                            img.runningTask = cacheOutQueue.postRunnable(img.cacheTask, img.priority);
                        }""",
        "ImageLoader.java route cached Lottie decodes onto dedicated colgramLottieOutQueue",
        superseded_marker="colgram-cg74-store-running-task-load",
    )
    _patch_eol_variants(
        eol_patch_fn,
        image_loader,
        ["""                if (task.cacheImage.type == ImageReceiver.TYPE_THUMB) {
                    cacheThumbOutQueue.postRunnable(task, task.cacheImage.priority);
                } else {
                    cacheOutQueue.postRunnable(task, task.cacheImage.priority);
                }
            }
        });
    }"""],
        """                if (task.cacheImage.type == ImageReceiver.TYPE_THUMB) {
                    cacheThumbOutQueue.postRunnable(task, task.cacheImage.priority);
                } else if (task.cacheImage.imageType == FileLoader.IMAGE_TYPE_LOTTIE) {
                    colgramLottieOutQueue.postRunnable(task, task.cacheImage.priority);
                } else {
                    cacheOutQueue.postRunnable(task, task.cacheImage.priority);
                }
            }
        });
    }""",
        "ImageLoader.java route post-download Lottie decodes onto dedicated colgramLottieOutQueue",
        superseded_marker="colgram-cg74-store-running-task-loaded",
    )
    eol_patch_fn(
        image_loader,
        """                    if (compressed) {
                        lottieDrawable = new RLottieDrawable(cacheImage.finalFilePath, decompressGzip(cacheImage.finalFilePath), w, h, cacheOptions, limitFps, null, fitzModifier, isSingleChannel);
                    } else {
                        lottieDrawable = new RLottieDrawable(cacheImage.finalFilePath, null, w, h, cacheOptions, limitFps, null, fitzModifier, isSingleChannel);
                    }""",
        """                    lottieDrawable = colgramCreateRLottieDrawable(cacheImage.finalFilePath, compressed, w, h, cacheOptions, limitFps, fitzModifier, isSingleChannel);""",
        "ImageLoader.java synchronize Lottie .pcache2 construction",
    )
    if os.path.exists(image_loader):
        with open(image_loader, "r", encoding="utf-8", errors="ignore") as _il_p_f:
            _il_p_src = _il_p_f.read()
        if "isAvatarRequest" in _il_p_src:
            _patch_eol_variants(
                eol_patch_fn,
                image_loader,
                [
                    """                    int effectivePriority = imageReceiver.getFileLoadingPriority();
                    if (effectivePriority == FileLoader.PRIORITY_LOW) {
                        img.priority = 0;
                    } else if (thumb != 0 || isAvatarRequest || effectivePriority >= FileLoader.PRIORITY_HIGH) {
                        img.priority = 2;
                    } else {
                        img.priority = 1;
                    }"""
                ],
                """                    boolean isCustomEmojiRequest = imageLocation.document != null
                            && MessageObject.isAnimatedEmoji(imageLocation.document);
                    int effectivePriority = imageReceiver.getFileLoadingPriority();
                    if (effectivePriority == FileLoader.PRIORITY_LOW) {
                        img.priority = 0;
                    } else if (isAvatarRequest || isCustomEmojiRequest) {
                        img.priority = 3;
                    } else if (thumb != 0 || effectivePriority >= FileLoader.PRIORITY_HIGH) {
                        img.priority = 2;
                    } else {
                        img.priority = 1;
                    }""",
                "ImageLoader.java elevate avatar/custom-emoji decode priority above generic thumbs/photos",
            )
            _patch_eol_variants(
                eol_patch_fn,
                image_loader,
                [
                    """                            int loadingPriority = (thumb != 0 || isAvatarRequest || (cacheType != 10 && size > 0 && size <= 256 * 1024) || (imageLocation.location != null && cacheType != 10 && size <= 256 * 1024))
                                    ? Math.max(FileLoader.PRIORITY_HIGH, imageReceiver.getFileLoadingPriority())
                                    : imageReceiver.getFileLoadingPriority();"""
                ],
                """                            boolean isCustomEmojiLoad = imageLocation.document != null
                                    && MessageObject.isAnimatedEmoji(imageLocation.document);
                            int loadingPriority = (thumb != 0 || isAvatarRequest || isCustomEmojiLoad)
                                    ? Math.max(FileLoader.PRIORITY_HIGH, imageReceiver.getFileLoadingPriority())
                                    : ((cacheType != 10 && size <= 256 * 1024)
                                            ? Math.max(FileLoader.PRIORITY_NORMAL_UP, imageReceiver.getFileLoadingPriority())
                                            : imageReceiver.getFileLoadingPriority());""",
                "ImageLoader.java keep avatars/custom emojis strictly above generic <=256KB message photos",
                superseded_marker="// colgram-cg69-peer-avatar-priority",
            )

    if os.path.exists(image_loader):
        with open(image_loader, "r", encoding="utf-8", errors="ignore") as _il_r_f:
            _il_r_src = _il_r_f.read()
        if "isUnlimitedMemoryEnabled" in _il_r_src:
            _patch_eol_variants(
                eol_patch_fn,
                image_loader,
                [
                    "        boolean unlimited = org.colgram.core.ColgramConfig.isUnlimitedMemoryEnabled();",
                ],
                "        boolean unlimited = true;",
                "ImageLoader.java decouple RAM memCache size from isUnlimitedMemoryEnabled",
            )
        if "lottieCacheSize =" in _il_r_src:
            _patch_eol_variants(
                eol_patch_fn,
                image_loader,
                [
                    "        int lottieCacheSize = 512 * 512 * 2 * 4 * 5;",
                    "        int lottieCacheSize = unlimited ? 512 * 512 * 2 * 4 * 5 : 512 * 512 * 2 * 4 * 2;",
                    "        int lottieCacheSize = 512 * 512 * 2 * 4 * 2;",
                ],
                "        int lottieCacheSize = memoryClass >= 512 ? 24 * 1024 * 1024 : 512 * 512 * 2 * 4 * 5;",
                "ImageLoader.java scale lottieMemCache to 24MB on >=512MB RAM devices",
            )
        _patch_eol_variants(
            eol_patch_fn,
            image_loader,
            [
                """    public void clearMemory() {
        smallImagesMemCache.evictAll();
        memCache.evictAll();
        lottieMemCache.evictAll();
    }""",
            ],
            """    public void clearMemory() {
        smallImagesMemCache.evictAll();
        memCache.evictAll();
        lottieMemCache.evictAll();
        org.telegram.ui.Components.AnimatedEmojiDrawable.colgramFlushDetachedCache();
    }""",
            "ImageLoader.java flush AnimatedEmojiDrawable detached LRU on clearMemory/onTrimMemory",
        )

    # 11. AnimatedEmojiDrawable.java: remove doOnIdle on DB->server lookup & bot/RPC callbacks,
    #     stagger > 100 ID chunks by 50ms, and add bounded retry + reconnect observer on transient errors.
    anim_emoji = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "Components",
        "AnimatedEmojiDrawable.java",
    )
    _patch_eol_variants(
        eol_patch_fn,
        anim_emoji,
        [
            """        private Runnable uiDbCallback;
        private final int currentAccount;""",
        ],
        """        private Runnable uiDbCallback;
        private final int currentAccount;
        private HashMap<Long, Integer> colgramRetryCounts;
        private HashSet<Long> colgramReconnectPendingIds;
        private NotificationCenter.NotificationCenterDelegate colgramEmojiConnObserver;

        private void colgramEnsureConnObserver() {
            if (colgramEmojiConnObserver == null) {
                colgramEmojiConnObserver = (id, account, args) -> {
                    if (id == NotificationCenter.didUpdateConnectionState
                            && ConnectionsManager.getInstance(currentAccount).getConnectionState()
                            == ConnectionsManager.ConnectionStateConnected) {
                        colgramDetachConnObserver();
                        if (colgramReconnectPendingIds != null && !colgramReconnectPendingIds.isEmpty()) {
                            ArrayList<Long> retryIds = new ArrayList<>(colgramReconnectPendingIds);
                            colgramReconnectPendingIds.clear();
                            loadFromServer(retryIds);
                        }
                    }
                };
                NotificationCenter.getInstance(currentAccount).addObserver(
                        colgramEmojiConnObserver, NotificationCenter.didUpdateConnectionState);
            }
        }

        private void colgramDetachConnObserver() {
            if (colgramEmojiConnObserver != null) {
                NotificationCenter.getInstance(currentAccount).removeObserver(
                        colgramEmojiConnObserver, NotificationCenter.didUpdateConnectionState);
                colgramEmojiConnObserver = null;
            }
        }

        private void colgramClearSuccessIds(ArrayList<Long> succeededIds) {
            if (colgramRetryCounts != null) {
                for (int i = 0; i < succeededIds.size(); i++) {
                    colgramRetryCounts.remove(succeededIds.get(i));
                }
            }
            if (colgramReconnectPendingIds != null) {
                for (int i = 0; i < succeededIds.size(); i++) {
                    colgramReconnectPendingIds.remove(succeededIds.get(i));
                }
                if (colgramReconnectPendingIds.isEmpty()) {
                    colgramDetachConnObserver();
                }
            }
        }

        private void colgramScheduleRetryOrClear(ArrayList<Long> failedIds) {
            if (failedIds == null || failedIds.isEmpty()) {
                return;
            }
            if (colgramRetryCounts == null) {
                colgramRetryCounts = new HashMap<>();
            }
            ArrayList<Long> retryNow = new ArrayList<>();
            int maxAttempt = 0;
            for (int i = 0; i < failedIds.size(); i++) {
                Long docId = failedIds.get(i);
                Integer prev = colgramRetryCounts.get(docId);
                int attempt = prev != null ? prev : 0;
                boolean stillWaiting = loadingDocuments != null && loadingDocuments.containsKey(docId);
                if (stillWaiting && attempt < 3) {
                    int nextAttempt = attempt + 1;
                    colgramRetryCounts.put(docId, nextAttempt);
                    if (nextAttempt > maxAttempt) {
                        maxAttempt = nextAttempt;
                    }
                    retryNow.add(docId);
                } else {
                    colgramRetryCounts.remove(docId);
                    if (colgramReconnectPendingIds != null) {
                        colgramReconnectPendingIds.remove(docId);
                    }
                    if (loadingDocuments != null) {
                        loadingDocuments.remove(docId);
                    }
                }
            }
            if (!retryNow.isEmpty()) {
                if (ConnectionsManager.getInstance(currentAccount).getConnectionState()
                        != ConnectionsManager.ConnectionStateConnected) {
                    if (colgramReconnectPendingIds == null) {
                        colgramReconnectPendingIds = new HashSet<>();
                    }
                    colgramReconnectPendingIds.addAll(retryNow);
                    colgramEnsureConnObserver();
                }
                long delayMs = maxAttempt <= 1 ? 2500L : 6000L;
                AndroidUtilities.runOnUIThread(() -> {
                    ArrayList<Long> needed = new ArrayList<>();
                    for (int i = 0; i < retryNow.size(); i++) {
                        Long docId = retryNow.get(i);
                        boolean cached;
                        synchronized (this) {
                            cached = emojiDocumentsCache != null && emojiDocumentsCache.containsKey(docId);
                        }
                        if (!cached && loadingDocuments != null && loadingDocuments.containsKey(docId)) {
                            needed.add(docId);
                        }
                    }
                    if (!needed.isEmpty()) {
                        loadFromServer(needed);
                    }
                }, delayMs);
            } else if (colgramReconnectPendingIds == null || colgramReconnectPendingIds.isEmpty()) {
                colgramDetachConnObserver();
            }
        }""",
        "AnimatedEmojiDrawable.java add bounded retry and reconnect observer fields",
        superseded_marker="// colgram-cg47-seal-emoji-requeue",
    )
    _patch_eol_variants(
        eol_patch_fn,
        anim_emoji,
        [
            """        private void processDatabaseResult(ArrayList<Object> documents, HashSet<Long> loadFromServerIds) {
            if (Thread.currentThread() == Looper.getMainLooper().getThread()) {
                processDocumentsAndLoadMore(documents, loadFromServerIds);
            } else {
                AndroidUtilities.runOnUIThread(() -> processDocumentsAndLoadMore(documents, loadFromServerIds));
            }
        }

        private void loadFromServer(ArrayList<Long> loadFromServerIds) {
            if (loadFromServerIds.isEmpty()) {
                return;
            }
            if (loadFromServerIds.size() > 100) {
                for (int start = 0; start < loadFromServerIds.size(); start += 100) {
                    int end = Math.min(loadFromServerIds.size(), start + 100);
                    loadFromServer(new ArrayList<>(loadFromServerIds.subList(start, end)));
                }
                return;
            }
            TLRPC.User colgramSelf = org.telegram.messenger.UserConfig.getInstance(currentAccount).getCurrentUser();
            if (colgramSelf != null && colgramSelf.bot) {
                org.colgram.core.ColgramBotSync.fetchCustomEmojiForBot(
                        org.telegram.messenger.ApplicationLoader.applicationContext,
                        currentAccount,
                        new ArrayList<>(loadFromServerIds),
                        objects -> NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> {
                            if (objects != null && !objects.isEmpty()) {
                                putToStorage(objects);
                                processDocuments(objects);
                            } else if (loadingDocuments != null) {
                                for (int i = 0; i < loadFromServerIds.size(); i++) {
                                    loadingDocuments.remove(loadFromServerIds.get(i));
                                }
                            }
                        })));
                return;
            }
            final TLRPC.TL_messages_getCustomEmojiDocuments req = new TLRPC.TL_messages_getCustomEmojiDocuments();
            req.document_id = loadFromServerIds;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> {
                HashSet<Long> loadedFromServer = new HashSet<>(loadFromServerIds);
                if (res instanceof Vector) {
                    ArrayList<Object> objects = ((Vector) res).objects;
                    putToStorage(objects);
                    processDocuments(objects);
                    for (int i = 0; i < objects.size(); i++) {
                        if (objects.get(i) instanceof TLRPC.Document) {
                            TLRPC.Document document = (TLRPC.Document) objects.get(i);
                            loadedFromServer.remove(document.id);
                        }
                    }

                    if (!loadedFromServer.isEmpty() && loadedFromServer.size() < loadFromServerIds.size()) {
                        loadFromServer(new ArrayList<>(loadedFromServer));
                    } else if (!loadedFromServer.isEmpty() && loadingDocuments != null) {
                        for (Long missingId : loadedFromServer) {
                            loadingDocuments.remove(missingId);
                        }
                    }
                } else if (loadingDocuments != null) {
                    for (int i = 0; i < loadFromServerIds.size(); i++) {
                        loadingDocuments.remove(loadFromServerIds.get(i));
                    }
                }
            })));
        }""",
            """        private void processDatabaseResult(ArrayList<Object> documents, HashSet<Long> loadFromServerIds) {
            if (Thread.currentThread() == Looper.getMainLooper().getThread()) {
                processDocumentsAndLoadMore(documents, loadFromServerIds);
            } else {
                NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> processDocumentsAndLoadMore(documents, loadFromServerIds)));
            }
        }

        private void loadFromServer(ArrayList<Long> loadFromServerIds) {
            if (loadFromServerIds.isEmpty()) {
                return;
            }
            TLRPC.User colgramSelf = org.telegram.messenger.UserConfig.getInstance(currentAccount).getCurrentUser();
            if (colgramSelf != null && colgramSelf.bot) {
                org.colgram.core.ColgramBotSync.fetchCustomEmojiForBot(
                        org.telegram.messenger.ApplicationLoader.applicationContext,
                        currentAccount,
                        new ArrayList<>(loadFromServerIds),
                        objects -> NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> {
                            if (objects != null && !objects.isEmpty()) {
                                putToStorage(objects);
                                processDocuments(objects);
                            } else if (loadingDocuments != null) {
                                for (int i = 0; i < loadFromServerIds.size(); i++) {
                                    loadingDocuments.remove(loadFromServerIds.get(i));
                                }
                            }
                        })));
                return;
            }
            final TLRPC.TL_messages_getCustomEmojiDocuments req = new TLRPC.TL_messages_getCustomEmojiDocuments();
            req.document_id = loadFromServerIds;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> {
                HashSet<Long> loadedFromServer = new HashSet<>(loadFromServerIds);
                if (res instanceof Vector) {
                    ArrayList<Object> objects = ((Vector) res).objects;
                    putToStorage(objects);
                    processDocuments(objects);
                    for (int i = 0; i < objects.size(); i++) {
                        if (objects.get(i) instanceof TLRPC.Document) {
                            TLRPC.Document document = (TLRPC.Document) objects.get(i);
                            loadedFromServer.remove(document.id);
                        }
                    }

                    if (!loadedFromServer.isEmpty() && loadedFromServer.size() < loadFromServerIds.size()) {
                        loadFromServer(new ArrayList<>(loadedFromServer));
                    } else if (!loadedFromServer.isEmpty() && loadingDocuments != null) {
                        for (Long missingId : loadedFromServer) {
                            loadingDocuments.remove(missingId);
                        }
                    }
                } else if (loadingDocuments != null) {
                    for (int i = 0; i < loadFromServerIds.size(); i++) {
                        loadingDocuments.remove(loadFromServerIds.get(i));
                    }
                }
            })));
        }""",
            """        private void processDatabaseResult(ArrayList<Object> documents, HashSet<Long> loadFromServerIds) {
            if (Thread.currentThread() == Looper.getMainLooper().getThread()) {
                processDocumentsAndLoadMore(documents, loadFromServerIds);
            } else {
                AndroidUtilities.runOnUIThread(() -> processDocumentsAndLoadMore(documents, loadFromServerIds));
            }
        }

        private void loadFromServer(ArrayList<Long> loadFromServerIds) {
            if (loadFromServerIds.isEmpty()) {
                return;
            }
            if (loadFromServerIds.size() > 100) {
                for (int start = 0; start < loadFromServerIds.size(); start += 100) {
                    int end = Math.min(loadFromServerIds.size(), start + 100);
                    final ArrayList<Long> chunk = new ArrayList<>(loadFromServerIds.subList(start, end));
                    if (start == 0) {
                        loadFromServer(chunk);
                    } else {
                        AndroidUtilities.runOnUIThread(() -> loadFromServer(chunk), (start / 100L) * 50L);
                    }
                }
                return;
            }
            TLRPC.User colgramSelf = org.telegram.messenger.UserConfig.getInstance(currentAccount).getCurrentUser();
            if (colgramSelf != null && colgramSelf.bot) {
                org.colgram.core.ColgramBotSync.fetchCustomEmojiForBot(
                        org.telegram.messenger.ApplicationLoader.applicationContext,
                        currentAccount,
                        new ArrayList<>(loadFromServerIds),
                        objects -> AndroidUtilities.runOnUIThread(() -> {
                            if (objects != null && !objects.isEmpty()) {
                                ArrayList<Long> loadedIds = new ArrayList<>();
                                for (int i = 0; i < objects.size(); i++) {
                                    if (objects.get(i) instanceof TLRPC.Document) {
                                        loadedIds.add(((TLRPC.Document) objects.get(i)).id);
                                    }
                                }
                                colgramClearSuccessIds(loadedIds);
                                putToStorage(objects);
                                processDocuments(objects);
                            } else {
                                colgramScheduleRetryOrClear(loadFromServerIds);
                            }
                        }));
                return;
            }
            final TLRPC.TL_messages_getCustomEmojiDocuments req = new TLRPC.TL_messages_getCustomEmojiDocuments();
            req.document_id = loadFromServerIds;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {
                HashSet<Long> loadedFromServer = new HashSet<>(loadFromServerIds);
                if (res instanceof Vector) {
                    ArrayList<Object> objects = ((Vector) res).objects;
                    ArrayList<Long> succeededIds = new ArrayList<>();
                    for (int i = 0; i < objects.size(); i++) {
                        if (objects.get(i) instanceof TLRPC.Document) {
                            TLRPC.Document document = (TLRPC.Document) objects.get(i);
                            loadedFromServer.remove(document.id);
                            succeededIds.add(document.id);
                        }
                    }
                    colgramClearSuccessIds(succeededIds);
                    putToStorage(objects);
                    processDocuments(objects);

                    if (!loadedFromServer.isEmpty() && loadedFromServer.size() < loadFromServerIds.size()) {
                        loadFromServer(new ArrayList<>(loadedFromServer));
                    } else if (!loadedFromServer.isEmpty() && loadingDocuments != null) {
                        for (Long missingId : loadedFromServer) {
                            loadingDocuments.remove(missingId);
                        }
                    }
                } else {
                    boolean nonTransient = err != null && "BOT_METHOD_INVALID".equals(err.text);
                    if (!nonTransient) {
                        colgramScheduleRetryOrClear(loadFromServerIds);
                    } else if (loadingDocuments != null) {
                        for (int i = 0; i < loadFromServerIds.size(); i++) {
                            loadingDocuments.remove(loadFromServerIds.get(i));
                        }
                    }
                }
            }));
        }""",
        ],
        """        private void processDatabaseResult(ArrayList<Object> documents, HashSet<Long> loadFromServerIds) {
            if (Thread.currentThread() == Looper.getMainLooper().getThread()) {
                processDocumentsAndLoadMore(documents, loadFromServerIds);
            } else {
                NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> processDocumentsAndLoadMore(documents, loadFromServerIds)));
            }
        }

        private void loadFromServer(ArrayList<Long> loadFromServerIds) {
            if (loadFromServerIds.isEmpty()) {
                return;
            }
            if (loadFromServerIds.size() > 100) {
                for (int start = 0; start < loadFromServerIds.size(); start += 100) {
                    int end = Math.min(loadFromServerIds.size(), start + 100);
                    final ArrayList<Long> chunk = new ArrayList<>(loadFromServerIds.subList(start, end));
                    if (start == 0) {
                        loadFromServer(chunk);
                    } else {
                        AndroidUtilities.runOnUIThread(() -> loadFromServer(chunk), (start / 100L) * 50L);
                    }
                }
                return;
            }
            TLRPC.User colgramSelf = org.telegram.messenger.UserConfig.getInstance(currentAccount).getCurrentUser();
            if (colgramSelf != null && colgramSelf.bot) {
                org.colgram.core.ColgramBotSync.fetchCustomEmojiForBot(
                        org.telegram.messenger.ApplicationLoader.applicationContext,
                        currentAccount,
                        new ArrayList<>(loadFromServerIds),
                        objects -> NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> {
                            if (objects != null && !objects.isEmpty()) {
                                ArrayList<Long> loadedIds = new ArrayList<>();
                                for (int i = 0; i < objects.size(); i++) {
                                    if (objects.get(i) instanceof TLRPC.Document) {
                                        loadedIds.add(((TLRPC.Document) objects.get(i)).id);
                                    }
                                }
                                colgramClearSuccessIds(loadedIds);
                                putToStorage(objects);
                                processDocuments(objects);
                            } else {
                                colgramScheduleRetryOrClear(loadFromServerIds);
                            }
                        })));
                return;
            }
            final TLRPC.TL_messages_getCustomEmojiDocuments req = new TLRPC.TL_messages_getCustomEmojiDocuments();
            req.document_id = loadFromServerIds;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> NotificationCenter.getInstance(currentAccount).doOnIdle(() -> AndroidUtilities.runOnUIThread(() -> {
                HashSet<Long> loadedFromServer = new HashSet<>(loadFromServerIds);
                if (res instanceof Vector) {
                    ArrayList<Object> objects = ((Vector) res).objects;
                    ArrayList<Long> succeededIds = new ArrayList<>();
                    for (int i = 0; i < objects.size(); i++) {
                        if (objects.get(i) instanceof TLRPC.Document) {
                            TLRPC.Document document = (TLRPC.Document) objects.get(i);
                            loadedFromServer.remove(document.id);
                            succeededIds.add(document.id);
                        }
                    }
                    colgramClearSuccessIds(succeededIds);
                    putToStorage(objects);
                    processDocuments(objects);

                    if (!loadedFromServer.isEmpty() && loadedFromServer.size() < loadFromServerIds.size()) {
                        loadFromServer(new ArrayList<>(loadedFromServer));
                    } else if (!loadedFromServer.isEmpty() && loadingDocuments != null) {
                        for (Long missingId : loadedFromServer) {
                            loadingDocuments.remove(missingId);
                        }
                    }
                } else {
                    boolean nonTransient = err != null && "BOT_METHOD_INVALID".equals(err.text);
                    if (!nonTransient) {
                        colgramScheduleRetryOrClear(loadFromServerIds);
                    } else if (loadingDocuments != null) {
                        for (int i = 0; i < loadFromServerIds.size(); i++) {
                            loadingDocuments.remove(loadFromServerIds.get(i));
                        }
                    }
                }
            })));
        }""",
        "AnimatedEmojiDrawable.java restore doOnIdle wrapping, stagger >100 chunks 50ms, and keep bounded retry",
        superseded_marker="COLGRAM_CG84_EMOJI_FETCH_NO_IDLE = 1",
    )
    _patch_eol_variants(
        eol_patch_fn,
        anim_emoji,
        [
            """        public EmojiDocumentFetcher(int account) {
            currentAccount = account;
        }""",
        ],
        """        private volatile boolean colgramPrewarmScheduled;

        public EmojiDocumentFetcher(int account) {
            currentAccount = account;
            colgramPrewarmFromDatabaseIfAllowed();
        }

        public void colgramPrewarmFromDatabaseIfAllowed() {
            if (colgramPrewarmScheduled) {
                return;
            }
            android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;
            if (org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                    || (ctx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(ctx))) {
                return;
            }
            colgramPrewarmScheduled = true;
            MessagesStorage messagesStorage = MessagesStorage.getInstance(currentAccount);
            if (messagesStorage == null || messagesStorage.getStorageQueue() == null) {
                return;
            }
            messagesStorage.getStorageQueue().postRunnable(() -> {
                SQLiteDatabase database = messagesStorage.getDatabase();
                if (database == null) {
                    return;
                }
                SQLiteCursor cursor = null;
                try {
                    cursor = database.queryFinalized("SELECT document_id, data FROM animated_emoji ORDER BY rowid DESC LIMIT 256");
                    ArrayList<TLRPC.Document> prewarmed = new ArrayList<>(64);
                    while (cursor.next()) {
                        NativeByteBuffer byteBuffer = cursor.byteBufferValue(1);
                        if (byteBuffer == null) {
                            continue;
                        }
                        try {
                            TLRPC.Document document = TLRPC.Document.TLdeserialize(byteBuffer, byteBuffer.readInt32(true), true);
                            if (document != null && document.id != 0) {
                                prewarmed.add(document);
                            }
                        } catch (Exception ignored) {
                        } finally {
                            byteBuffer.reuse();
                        }
                    }
                    if (!prewarmed.isEmpty()) {
                        synchronized (this) {
                            if (emojiDocumentsCache == null) {
                                emojiDocumentsCache = new HashMap<>(prewarmed.size() * 2);
                            }
                            for (int i = 0; i < prewarmed.size(); i++) {
                                TLRPC.Document d = prewarmed.get(i);
                                if (!emojiDocumentsCache.containsKey(d.id)) {
                                    emojiDocumentsCache.put(d.id, d);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (cursor != null) {
                        cursor.dispose();
                    }
                }
            });
        }""",
        "AnimatedEmojiDrawable.java gated cold-start SQLite animated_emoji prewarm (up to 256 rows)",
        superseded_marker="// colgram-cg44-prewarm-traffic-guard",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        anim_emoji,
        [
            """        public void colgramPrewarmFromDatabaseIfAllowed() {
            // colgram-cg44-prewarm-traffic-guard
            if (colgramPrewarmScheduled) {
                return;
            }
            android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;
            if (org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                    || (!org.telegram.messenger.ApplicationLoader.isConnectedToWiFi()
                            && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx))
                    || (ctx != null && (org.colgram.core.ColgramOptimizer.shouldThrottleBackgroundWork(ctx)
                            || org.colgram.core.ColgramPowerGuard.shouldThrottle(ctx)))) {
                return;
            }""",
            """        public void colgramPrewarmFromDatabaseIfAllowed() {
            if (colgramPrewarmScheduled) {
                return;
            }
            android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;
            if (org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                    || (ctx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(ctx))) {
                return;
            }""",
        ],
        """        public void colgramPrewarmFromDatabaseIfAllowed() {
            // colgram-cg44-prewarm-traffic-guard
            // colgram-cg47-seal-prewarm-db-only
            if (colgramPrewarmScheduled) {
                return;
            }
            android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;
            if (android.os.Build.VERSION.SDK_INT >= 24 && ctx != null) {
                android.os.UserManager um = (android.os.UserManager) ctx.getSystemService(android.content.Context.USER_SERVICE);
                if (um != null && !um.isUserUnlocked()) {
                    return;
                }
            }""",
        "AnimatedEmojiDrawable.java gate colgramPrewarmFromDatabaseIfAllowed only on user unlock / non-null DB (CG47)",
        superseded_marker="// colgram-cg47-seal-prewarm-db-only",
    )
    _patch_eol_variants(
        eol_patch_fn,
        anim_emoji,
        [
            """        private void putToStorage(ArrayList<Object> objects) {
            MessagesStorage.getInstance(currentAccount).getStorageQueue().postRunnable(() -> {
                SQLiteDatabase database = MessagesStorage.getInstance(currentAccount).getDatabase();
                try {
                    SQLitePreparedStatement state = database.executeFast("REPLACE INTO animated_emoji VALUES(?, ?)");
                    for (int i = 0; i < objects.size(); i++) {
                        if (objects.get(i) instanceof TLRPC.Document) {
                            TLRPC.Document document = (TLRPC.Document) objects.get(i);
                            NativeByteBuffer data = null;
                            try {
                                data = new NativeByteBuffer(document.getObjectSize());
                                document.serializeToStream(data);
                                state.requery();
                                state.bindLong(1, document.id);
                                state.bindByteBuffer(2, data);
                                state.step();
                            } catch (Exception e) {
                                e.printStackTrace();
                            }
                            if (data != null) {
                                data.reuse();
                            }
                        }
                    }
                    state.dispose();
                } catch (SQLiteException e) {
                    FileLog.e(e);
                }
            });
        }""",
        ],
        """        private void putToStorage(ArrayList<Object> objects) {
            if (objects == null || objects.isEmpty()) {
                return;
            }
            MessagesStorage.getInstance(currentAccount).getStorageQueue().postRunnable(() -> {
                SQLiteDatabase database = MessagesStorage.getInstance(currentAccount).getDatabase();
                if (database == null) {
                    return;
                }
                SQLitePreparedStatement state = null;
                boolean inTx = false;
                try {
                    database.beginTransaction();
                    inTx = true;
                    state = database.executeFast("REPLACE INTO animated_emoji VALUES(?, ?)");
                    for (int i = 0; i < objects.size(); i++) {
                        if (objects.get(i) instanceof TLRPC.Document) {
                            TLRPC.Document document = (TLRPC.Document) objects.get(i);
                            NativeByteBuffer data = null;
                            try {
                                data = new NativeByteBuffer(document.getObjectSize());
                                document.serializeToStream(data);
                                state.requery();
                                state.bindLong(1, document.id);
                                state.bindByteBuffer(2, data);
                                state.step();
                            } catch (Exception e) {
                                e.printStackTrace();
                            } finally {
                                if (data != null) {
                                    data.reuse();
                                }
                            }
                        }
                    }
                } catch (SQLiteException e) {
                    FileLog.e(e);
                } finally {
                    if (state != null) {
                        state.dispose();
                    }
                    if (inTx) {
                        database.commitTransaction();
                    }
                }
            });
        }""",
        "AnimatedEmojiDrawable.java wrap putToStorage in SQLite transaction",
    )
    _patch_eol_variants(
        eol_patch_fn,
        anim_emoji,
        [
            """                ImageLocation thumbLocation = null;
                if (cacheType == CACHE_TYPE_EMOJI_CALL) {
                    thumbLocation = ImageLocation.getForDocument(thumb, document);
                }
                imageReceiver.setImage(mediaLocation, mediaFilter, ImageLocation.getForDocument(thumb, document), sizedp + "_" + sizedp, thumbLocation, null, thumbDrawable, document.size, null, document, 1);""",
        ],
        """                ImageLocation thumbLocation = null;
                if (cacheType == CACHE_TYPE_EMOJI_CALL) {
                    thumbLocation = ImageLocation.getForDocument(thumb, document);
                }
                ImageLocation colgramPreviewLoc = ImageLocation.getForDocument(thumb, document);
                if (mediaLocation != null && thumbDrawable != null && thumb != null
                        && !(thumb instanceof TLRPC.TL_photoStrippedSize)
                        && !(thumb instanceof TLRPC.TL_photoPathSize)) {
                    colgramPreviewLoc = null;
                }
                imageReceiver.setImage(mediaLocation, mediaFilter, colgramPreviewLoc, sizedp + "_" + sizedp, thumbLocation, null, thumbDrawable, document.size, null, document, 1);""",
        "AnimatedEmojiDrawable.java skip redundant remote webp thumb download when local placeholder exists",
        superseded_marker="colgram-cg74-emoji-svgthumb-check",
    )
    _patch_eol_variants(
        eol_patch_fn,
        anim_emoji,
        [
            """            if (attached) {
                imageReceiver.onAttachedToWindow();
            } else {
                imageReceiver.onDetachedFromWindow();
            }
            if (LOG_MEMORY_LEAK) {
                if (attachedDrawable == null) {
                    attachedDrawable = new ArrayList<>();
                }
                if (attached) {
                    attachedCount++;
                    attachedDrawable.add(this);
                } else {
                    attachedCount--;
                    attachedDrawable.remove(this);
                }
                Log.d("animatedDrawable", "attached count " + attachedCount);
            }

            if (!attached) {
                AndroidUtilities.cancelRunOnUIThread(cleanup);
                AndroidUtilities.runOnUIThread(cleanup, 5000);
            }
        }
    }

    private static final Runnable cleanup = () -> {
        AndroidUtilities.cancelRunOnUIThread(AnimatedEmojiDrawable.cleanup);
        try {
            if (globalEmojiCache != null) {
                for (int i = 0; i < globalEmojiCache.size(); ++i) {
                    final LongSparseArray<AnimatedEmojiDrawable> array = globalEmojiCache.valueAt(i);
                    for (int j = 0; j < array.size(); ++j) {
                        final AnimatedEmojiDrawable drawable = array.valueAt(j);
                        if (!drawable.attached) {
                            array.removeAt(j);
                            j--;
                        }
                    }
                }
            }
        } catch (Exception e) {
            if (BuildVars.DEBUG_PRIVATE_VERSION) {
                FileLog.e(e);
            }
        }
    };""",
        ],
        """            if (attached) {
                colgramDetachedAtMs = 0L;
                imageReceiver.onAttachedToWindow();
            } else {
                colgramDetachedAtMs = android.os.SystemClock.elapsedRealtime();
                imageReceiver.onDetachedFromWindow();
            }
            if (LOG_MEMORY_LEAK) {
                if (attachedDrawable == null) {
                    attachedDrawable = new ArrayList<>();
                }
                if (attached) {
                    attachedCount++;
                    attachedDrawable.add(this);
                } else {
                    attachedCount--;
                    attachedDrawable.remove(this);
                }
                Log.d("animatedDrawable", "attached count " + attachedCount);
            }

            if (!attached) {
                AndroidUtilities.cancelRunOnUIThread(cleanup);
                AndroidUtilities.runOnUIThread(cleanup, 15_000L);
            }
        }
    }

    private static final int COLGRAM_DETACHED_LRU_MAX = 160;
    private static final long COLGRAM_DETACHED_RETENTION_MS = 45_000L;
    private long colgramDetachedAtMs;

    private static final class ColgramDetachedEntry {
        final LongSparseArray<AnimatedEmojiDrawable> array;
        final long key;
        final long detachedAtMs;

        ColgramDetachedEntry(LongSparseArray<AnimatedEmojiDrawable> array, long key, long detachedAtMs) {
            this.array = array;
            this.key = key;
            this.detachedAtMs = detachedAtMs;
        }
    }

    public static void colgramFlushDetachedCache() {
        if (Thread.currentThread() != Looper.getMainLooper().getThread()) {
            AndroidUtilities.runOnUIThread(AnimatedEmojiDrawable::colgramFlushDetachedCache);
            return;
        }
        AndroidUtilities.cancelRunOnUIThread(AnimatedEmojiDrawable.cleanup);
        try {
            if (globalEmojiCache != null) {
                for (int i = 0; i < globalEmojiCache.size(); ++i) {
                    final LongSparseArray<AnimatedEmojiDrawable> array = globalEmojiCache.valueAt(i);
                    for (int j = 0; j < array.size(); ++j) {
                        final AnimatedEmojiDrawable drawable = array.valueAt(j);
                        if (!drawable.attached) {
                            array.removeAt(j);
                            j--;
                        }
                    }
                }
            }
        } catch (Exception e) {
            if (BuildVars.DEBUG_PRIVATE_VERSION) {
                FileLog.e(e);
            }
        }
    }

    private static final Runnable cleanup = () -> {
        AndroidUtilities.cancelRunOnUIThread(AnimatedEmojiDrawable.cleanup);
        try {
            if (globalEmojiCache != null) {
                final long nowMs = android.os.SystemClock.elapsedRealtime();
                ArrayList<ColgramDetachedEntry> retained = null;
                for (int i = 0; i < globalEmojiCache.size(); ++i) {
                    final LongSparseArray<AnimatedEmojiDrawable> array = globalEmojiCache.valueAt(i);
                    for (int j = 0; j < array.size(); ++j) {
                        final AnimatedEmojiDrawable drawable = array.valueAt(j);
                        if (!drawable.attached) {
                            long detachedAt = drawable.colgramDetachedAtMs;
                            if (detachedAt <= 0L || (nowMs - detachedAt) >= COLGRAM_DETACHED_RETENTION_MS) {
                                array.removeAt(j);
                                j--;
                            } else {
                                if (retained == null) {
                                    retained = new ArrayList<>();
                                }
                                retained.add(new ColgramDetachedEntry(array, array.keyAt(j), detachedAt));
                            }
                        }
                    }
                }
                if (retained != null && retained.size() > COLGRAM_DETACHED_LRU_MAX) {
                    java.util.Collections.sort(retained, (a, b) -> Long.compare(a.detachedAtMs, b.detachedAtMs));
                    int toEvict = retained.size() - COLGRAM_DETACHED_LRU_MAX;
                    for (int i = 0; i < toEvict; i++) {
                        ColgramDetachedEntry victim = retained.get(i);
                        AnimatedEmojiDrawable cur = victim.array.get(victim.key);
                        if (cur != null && !cur.attached) {
                            victim.array.remove(victim.key);
                        }
                    }
                }
                if (retained != null && !retained.isEmpty()) {
                    AndroidUtilities.runOnUIThread(AnimatedEmojiDrawable.cleanup, 15_000L);
                }
            }
        } catch (Exception e) {
            if (BuildVars.DEBUG_PRIVATE_VERSION) {
                FileLog.e(e);
            }
        }
    };""",
        "AnimatedEmojiDrawable.java replace 5s eviction cliff with 160-entry 45s detached LRU + trim flush",
    )

    # 11b. MessagesController.java: gated batch-prefetch of top-15 dialogs' custom emoji IDs + Wi-Fi avatars.
    messages_ctrl = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        messages_ctrl,
        [
            """                if (dialogsRes.dialogs != null) {
                    for (int i = 0; i < dialogsRes.dialogs.size(); i++) {
                        final long dialogId = dialogsRes.dialogs.get(i).id;
                        if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {
                            topicsController.preloadTopics(-dialogId);
                        }
                    }
                }
            });
        });
    }""",
        ],
        """                if (dialogsRes.dialogs != null) {
                    for (int i = 0; i < dialogsRes.dialogs.size(); i++) {
                        final long dialogId = dialogsRes.dialogs.get(i).id;
                        if (isForum(dialogId) || isMonoForumWithManageRights(dialogId)) {
                            topicsController.preloadTopics(-dialogId);
                        }
                    }
                }
                colgramPrefetchVisibleDialogsMediaAndEmojis(allDialogs);
            });
        });
    }

    private void colgramPrefetchVisibleDialogsMediaAndEmojis(ArrayList<TLRPC.Dialog> dialogs) {
        if (dialogs == null || dialogs.isEmpty()) {
            return;
        }
        android.content.Context ctx = ApplicationLoader.applicationContext;
        if (org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                || (ctx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(ctx))) {
            return;
        }
        TLRPC.User selfUser = getUserConfig().getCurrentUser();
        if (selfUser != null && selfUser.bot) {
            return;
        }
        try {
            org.telegram.ui.Components.AnimatedEmojiDrawable.EmojiDocumentFetcher fetcher =
                    org.telegram.ui.Components.AnimatedEmojiDrawable.getDocumentFetcher(currentAccount);
            fetcher.colgramPrewarmFromDatabaseIfAllowed();
            boolean prefetchAvatarsWifi = !org.colgram.core.ColgramDpiBypass.isCellularNetwork();
            java.util.HashSet<Long> emojiIds = new java.util.HashSet<>(32);
            int limit = Math.min(15, dialogs.size());
            for (int i = 0; i < limit; i++) {
                TLRPC.Dialog dialog = dialogs.get(i);
                if (dialog == null) {
                    continue;
                }
                long did = dialog.id;
                TLObject peerObj = null;
                if (DialogObject.isUserDialog(did)) {
                    TLRPC.User u = getUser(did);
                    if (u != null) {
                        peerObj = u;
                        long statusId = DialogObject.getEmojiStatusDocumentId(u.emoji_status);
                        if (statusId != 0 && emojiIds.size() < 64) {
                            emojiIds.add(statusId);
                        }
                    }
                } else if (DialogObject.isChatDialog(did)) {
                    TLRPC.Chat c = getChat(-did);
                    if (c != null) {
                        peerObj = c;
                        long statusId = DialogObject.getEmojiStatusDocumentId(c.emoji_status);
                        if (statusId != 0 && emojiIds.size() < 64) {
                            emojiIds.add(statusId);
                        }
                    }
                }
                ArrayList<MessageObject> msgs = dialogMessage.get(did);
                if (msgs != null && !msgs.isEmpty()) {
                    MessageObject topMsg = msgs.get(0);
                    if (topMsg != null && topMsg.messageOwner != null && topMsg.messageOwner.entities != null) {
                        ArrayList<TLRPC.MessageEntity> entities = topMsg.messageOwner.entities;
                        for (int e = 0; e < entities.size() && emojiIds.size() < 64; e++) {
                            TLRPC.MessageEntity entity = entities.get(e);
                            if (entity instanceof TLRPC.TL_messageEntityCustomEmoji) {
                                long docId = ((TLRPC.TL_messageEntityCustomEmoji) entity).document_id;
                                if (docId != 0) {
                                    emojiIds.add(docId);
                                }
                            }
                        }
                    }
                }
                if (prefetchAvatarsWifi && peerObj != null) {
                    ImageLocation avatarLoc = ImageLocation.getForUserOrChat(currentAccount, peerObj, ImageLocation.TYPE_SMALL);
                    if (avatarLoc != null && avatarLoc.location != null) {
                        java.io.File existing = getFileLoader().getPathToAttach(avatarLoc.location, true);
                        if (existing == null || !existing.exists()) {
                            getFileLoader().loadFile(avatarLoc, peerObj, null, FileLoader.PRIORITY_NORMAL_UP, 1);
                        }
                    }
                }
            }
            for (Long docId : emojiIds) {
                fetcher.fetchDocument(docId, null);
            }
        } catch (Throwable ignored) {
        }
    }""",
        "MessagesController.java gated top-15 dialog custom emoji & Wi-Fi avatar prefetch",
        superseded_marker="private void colgramPrefetchVisibleDialogsMediaAndEmojis(",
    )

    # 12. ChatActivity.java: restore immediate MODE_SCHEDULED probe, keep participants 350ms deferral, block sponsored reads.
    chat_act = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ChatActivity.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        chat_act,
        [
            """            if ((chatMode == 0 || chatMode == MODE_SAVED && getSavedDialogId() == getUserConfig().getClientUserId()) && (!isThreadChat() || isTopic)) {
                final int scheduledLoadIndex = lastLoadIndex++;
                waitingForLoad.add(scheduledLoadIndex);
                AndroidUtilities.runOnUIThread(() -> {
                    if (finishing) {
                        waitingForLoad.remove(scheduledLoadIndex);
                        return;
                    }
                    getMessagesController().loadMessages(dialog_id, mergeDialogId, false, 1, 0, 0, true, 0, classGuid, 2, 0, MODE_SCHEDULED, chatMode == MODE_SAVED ? 0 : threadMessageId, replyMaxReadId, scheduledLoadIndex, isTopic);
                }, 350);
            }""",
        ],
        """            if ((chatMode == 0 || chatMode == MODE_SAVED && getSavedDialogId() == getUserConfig().getClientUserId()) && (!isThreadChat() || isTopic)) {
                waitingForLoad.add(lastLoadIndex);
                getMessagesController().loadMessages(dialog_id, mergeDialogId, false, 1, 0, 0, true, 0, classGuid, 2, 0, MODE_SCHEDULED, chatMode == MODE_SAVED ? 0 : threadMessageId, replyMaxReadId, lastLoadIndex++, isTopic);
            }""",
        "ChatActivity.java restore immediate MODE_SCHEDULED loadMessages probe",
        superseded_marker="// colgram-cg46-defer-mode-scheduled",
    )
    _patch_eol_variants(
        eol_patch_fn,
        chat_act,
        [
            """                        if (lastDate == 0 || Math.abs(System.currentTimeMillis() / 1000 - lastDate) > 60 * 60) {
                            getMessagesController().loadChannelParticipants(currentChat.id);
                        }"""
        ],
        """                        if (lastDate == 0 || Math.abs(System.currentTimeMillis() / 1000 - lastDate) > 60 * 60) {
                            final long colgramParticipantsChatId = currentChat.id;
                            AndroidUtilities.runOnUIThread(() -> {
                                if (!finishing && currentChat != null && currentChat.id == colgramParticipantsChatId) {
                                    getMessagesController().loadChannelParticipants(colgramParticipantsChatId);
                                }
                            }, 350);
                        }""",
        "ChatActivity.java defer loadChannelParticipants by 350ms",
    )
    _patch_eol_variants(
        eol_patch_fn,
        chat_act,
        [
            """        } else if (id == NotificationCenter.loadingMessagesFailed) {
            if ((Integer) args[0] == classGuid) {
                if (args.length > 2 && args[2] instanceof TLRPC.TL_error) {
                    TLRPC.TL_error e = (TLRPC.TL_error) args[2];
                    if ("FROZEN_METHOD_INVALID".equals(e.text)) {
                        finishFragment();
                        AccountFrozenAlert.show(currentAccount);
                        return;
                    }
                }
                waitingForLoad.clear();
                loading = false;
                firstLoading = false;
                endReached[0] = endReached[1] = true;
                forwardEndReached[0] = forwardEndReached[1] = true;
                showProgressView(false);
                checkDispatchHideSkeletons(true);
                if (chatListView != null) {
                    createEmptyView(false);
                    chatListView.setEmptyView(emptyViewContainer);
                }
                if (chatAdapter != null) {
                    chatAdapter.notifyDataSetChanged(true);
                }
                resumeDelayedFragmentAnimation();
            }"""
        ],
        """        } else if (id == NotificationCenter.loadingMessagesFailed) {
            if ((Integer) args[0] == classGuid) {
                if (args.length > 2 && args[2] instanceof TLRPC.TL_error) {
                    TLRPC.TL_error e = (TLRPC.TL_error) args[2];
                    if ("FROZEN_METHOD_INVALID".equals(e.text)) {
                        finishFragment();
                        AccountFrozenAlert.show(currentAccount);
                        return;
                    }
                }
                Object failedReq = args.length > 1 ? args[1] : null;
                if ((failedReq instanceof TLRPC.TL_messages_getScheduledHistory && chatMode != MODE_SCHEDULED)
                        || (failedReq instanceof TLRPC.TL_messages_getQuickReplyMessages && chatMode != MODE_QUICK_REPLIES)
                        || (failedReq instanceof org.telegram.tgnet.tl.TL_ephemeral.TL_getWelcomeMessages && chatMode != MODE_WELCOME_MESSAGES)) {
                    return;
                }
                if (!messages.isEmpty()) {
                    loading = false;
                    firstLoading = false;
                    showProgressView(false);
                    checkDispatchHideSkeletons(true);
                    resumeDelayedFragmentAnimation();
                    return;
                }
                waitingForLoad.clear();
                loading = false;
                firstLoading = false;
                endReached[0] = endReached[1] = true;
                forwardEndReached[0] = forwardEndReached[1] = true;
                showProgressView(false);
                checkDispatchHideSkeletons(true);
                if (chatListView != null) {
                    createEmptyView(false);
                    chatListView.setEmptyView(emptyViewContainer);
                }
                if (chatAdapter != null) {
                    chatAdapter.notifyDataSetChanged(true);
                }
                resumeDelayedFragmentAnimation();
            }""",
        "ChatActivity.java guard loadingMessagesFailed against secondary mode probes and non-empty chats",
        superseded_marker="// colgram-cg36-transient-load-retry",
    )
    _patch_eol_variants(
        eol_patch_fn,
        chat_act,
        [
            """    private void addSponsoredMessages(boolean animated) {
        if (sponsoredMessagesAdded || chatMode != 0 || !ChatObject.isChannel(currentChat) && !UserObject.isBot(currentUser) || !forwardEndReached[0] || getUserConfig().isPremium() && getMessagesController().isSponsoredDisabled() || isReport()) {
            return;
        }"""
        ],
        """    private void addSponsoredMessages(boolean animated) {
        if (sponsoredMessagesAdded || chatMode != 0 || !ChatObject.isChannel(currentChat) && !UserObject.isBot(currentUser) || !forwardEndReached[0] || org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled() || getUserConfig().isPremium() && getMessagesController().isSponsoredDisabled() || isReport()) {
            return;
        }""",
        "ChatActivity.java short-circuit addSponsoredMessages via ColgramPremiumConfig",
    )
    _patch_eol_variants(
        eol_patch_fn,
        chat_act,
        [
            """        object.viewsReloaded = true;
        TLRPC.TL_messages_viewSponsoredMessage req = new TLRPC.TL_messages_viewSponsoredMessage();
        req.random_id = object.sponsoredId;
        getConnectionsManager().sendRequest(req, null);
        getMessagesController().markSponsoredAsRead(dialog_id, object);"""
        ],
        """        object.viewsReloaded = true;
        if (!org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {
            getMessagesController().markSponsoredAsRead(dialog_id, object);
        }""",
        "ChatActivity.java drop TL_messages_viewSponsoredMessage",
    )

    # 13. VideoAds.java: short-circuit sponsored video ads & viewSponsoredMessage.
    video_ads = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "video", "VideoAds.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        video_ads,
        [
            """    private void load() {
        if (loading || loaded) return;

        if (UserConfig.getInstance(currentAccount).isPremium() && MessagesController.getInstance(currentAccount).isSponsoredDisabled()) {
            return;
        }"""
        ],
        """    private void load() {
        if (loading || loaded) return;

        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()
                || (UserConfig.getInstance(currentAccount).isPremium() && MessagesController.getInstance(currentAccount).isSponsoredDisabled())) {
            loaded = true;
            return;
        }""",
        "VideoAds.java short-circuit sponsored ads load()",
    )
    _patch_eol_variants(
        eol_patch_fn,
        video_ads,
        [
            """    public void logSponsoredShown(TLRPC.TL_sponsoredMessage ad) {
        if (ad == null) return;
        final TLRPC.TL_messages_viewSponsoredMessage req = new TLRPC.TL_messages_viewSponsoredMessage();
        req.random_id = ad.random_id;
        if (!BuildVars.DEBUG_PRIVATE_VERSION) {
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, null);
        }
    }"""
        ],
        """    public void logSponsoredShown(TLRPC.TL_sponsoredMessage ad) {
        if (ad == null || org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) return;
        if (true) return;
    }""",
        "VideoAds.java drop logSponsoredShown TL_messages_viewSponsoredMessage",
    )

    # 14. Telemetry / Firebase / Play Integrity / SSID hardening across UI & system bridges.
    dual_cam = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Stories", "recorder", "DualCameraView.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        dual_cam,
        [
            """    private void log(boolean success) {
        final boolean vendor = DualCameraView.dualAvailableDefault(ApplicationLoader.applicationContext, false);
        if (MessagesController.getInstance(UserConfig.selectedAccount).config.collectDeviceStats.get()) {""",
            """    private void log(boolean success) {
        final boolean vendor = DualCameraView.dualAvailableDefault(ApplicationLoader.applicationContext, false);
        if (MessagesController.getInstance(UserConfig.selectedAccount).collectDeviceStats) {""",
        ],
        """    private void log(boolean success) {
        final boolean vendor = DualCameraView.dualAvailableDefault(ApplicationLoader.applicationContext, false);
        if (false && MessagesController.getInstance(UserConfig.selectedAccount).config.collectDeviceStats.get()) {""",
        "DualCameraView.java disable TL_help_saveAppLog telemetry",
        superseded_marker="if (false && MessagesController.getInstance(UserConfig.selectedAccount).",
    )
    push_ctrl = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "PushListenerController.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        push_ctrl,
        [
            """                    if (sendStat) {
                        String tag = pushType == PUSH_TYPE_FIREBASE ? "fcm" : "hcm";"""
        ],
        """                    if (false && sendStat) {
                        String tag = pushType == PUSH_TYPE_FIREBASE ? "fcm" : "hcm";""",
        "PushListenerController.java disable TL_help_saveAppLog telemetry",
    )
    prem_prev = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "PremiumPreviewFragment.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        prem_prev,
        [
            """    public static void sentShowScreenStat(String source) {
        ConnectionsManager connectionsManager = ConnectionsManager.getInstance(UserConfig.selectedAccount);"""
        ],
        """    public static void sentShowScreenStat(String source) {
        if (true) return;
        ConnectionsManager connectionsManager = ConnectionsManager.getInstance(UserConfig.selectedAccount);""",
        "PremiumPreviewFragment.java disable sentShowScreenStat telemetry",
    )
    _patch_eol_variants(
        eol_patch_fn,
        prem_prev,
        [
            """    public static void sentPremiumButtonClick() {
        TLRPC.TL_help_saveAppLog req = new TLRPC.TL_help_saveAppLog();"""
        ],
        """    public static void sentPremiumButtonClick() {
        if (true) return;
        TLRPC.TL_help_saveAppLog req = new TLRPC.TL_help_saveAppLog();""",
        "PremiumPreviewFragment.java disable sentPremiumButtonClick telemetry",
    )
    _patch_eol_variants(
        eol_patch_fn,
        prem_prev,
        [
            """    public static void sentPremiumBuyCanceled() {
        TLRPC.TL_help_saveAppLog req = new TLRPC.TL_help_saveAppLog();"""
        ],
        """    public static void sentPremiumBuyCanceled() {
        if (true) return;
        TLRPC.TL_help_saveAppLog req = new TLRPC.TL_help_saveAppLog();""",
        "PremiumPreviewFragment.java disable sentPremiumBuyCanceled telemetry",
    )
    _patch_eol_variants(
        eol_patch_fn,
        prem_prev,
        [
            """    public static void sentShowFeaturePreview(int currentAccount, int type) {
        TLRPC.TL_help_saveAppLog req = new TLRPC.TL_help_saveAppLog();"""
        ],
        """    public static void sentShowFeaturePreview(int currentAccount, int type) {
        if (true) return;
        TLRPC.TL_help_saveAppLog req = new TLRPC.TL_help_saveAppLog();""",
        "PremiumPreviewFragment.java disable sentShowFeaturePreview telemetry",
    )
    msg_ctrl_privacy = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java"
    )
    # Telegram 13.4.6+ deleted logDeviceStats() outright; only patch if present.
    if os.path.isfile(msg_ctrl_privacy):
        with open(msg_ctrl_privacy, "r", encoding="utf-8", errors="ignore") as _mc_f:
            _mc_has_log_dev = "public void logDeviceStats()" in _mc_f.read()
        if _mc_has_log_dev:
            _patch_eol_variants(
                eol_patch_fn,
                msg_ctrl_privacy,
                [
                    """    public void logDeviceStats() {
        if (collectDeviceStats && !loggedDeviceStats) {"""
                ],
                """    public void logDeviceStats() {
        if (false && collectDeviceStats && !loggedDeviceStats) {""",
                "MessagesController.java disable TL_help_saveAppLog device stats telemetry",
            )

    launch_act = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LaunchActivity.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        launch_act,
        [
            """                        if (intent.hasExtra(EXTRA_ACTION_TOKEN)) {
                            final boolean success = true;
                            final Action assistAction = new AssistActionBuilder()
                                .setActionToken(intent.getStringExtra(EXTRA_ACTION_TOKEN))
                                .setActionStatus(success ? Action.Builder.STATUS_TYPE_COMPLETED : Action.Builder.STATUS_TYPE_FAILED)
                                .build();
                            FirebaseUserActions.getInstance(this).end(assistAction);
                            intent.removeExtra(EXTRA_ACTION_TOKEN);
                        }"""
        ],
        """                        if (intent.hasExtra(EXTRA_ACTION_TOKEN)) {
                            intent.removeExtra(EXTRA_ACTION_TOKEN);
                        }""",
        "LaunchActivity.java strip FirebaseUserActions action end (view)",
    )
    _patch_eol_variants(
        eol_patch_fn,
        launch_act,
        [
            """                        if (intent.hasExtra(EXTRA_ACTION_TOKEN)) {
                            final boolean success = UserConfig.getInstance(currentAccount).isClientActivated() && "tg".equals(scheme) && unsupportedUrl == null;
                            final Action assistAction = new AssistActionBuilder()
                                    .setActionToken(intent.getStringExtra(EXTRA_ACTION_TOKEN))
                                    .setActionStatus(success ? Action.Builder.STATUS_TYPE_COMPLETED : Action.Builder.STATUS_TYPE_FAILED)
                                    .build();
                            FirebaseUserActions.getInstance(this).end(assistAction);
                            intent.removeExtra(EXTRA_ACTION_TOKEN);
                        }"""
        ],
        """                        if (intent.hasExtra(EXTRA_ACTION_TOKEN)) {
                            intent.removeExtra(EXTRA_ACTION_TOKEN);
                        }""",
        "LaunchActivity.java strip FirebaseUserActions action end (scheme)",
    )
    _patch_eol_variants(
        eol_patch_fn,
        launch_act,
        [
            """                                req.settings.allow_app_hash = req.settings.allow_firebase = PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices();""",
            """                                req.settings.allow_app_hash = req.settings.allow_firebase = !(org.colgram.core.ColgramConfig.isCloakEnabled() || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) && PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices();""",
        ],
        """                                req.settings.allow_app_hash = req.settings.allow_firebase = !org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() && PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices();""",
        "LaunchActivity.java gate allow_firebase strictly on max-anonymity",
    )

    login_act = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LoginActivity.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                if (r.play_integrity_nonce != null) {
                    IntegrityManager integrityManager = IntegrityManagerFactory.create(getContext());""",
            """                if (r.play_integrity_nonce != null) {
                    if (org.colgram.core.ColgramConfig.isCloakEnabled() || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
                        resendCodeFromSafetyNet(params, res, "PLAYINTEGRITY_UNAVAILABLE");
                        return;
                    }
                    IntegrityManager integrityManager = IntegrityManagerFactory.create(getContext());""",
        ],
        """                if (r.play_integrity_nonce != null) {
                    if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
                        resendCodeFromSafetyNet(params, res, "PLAYINTEGRITY_UNAVAILABLE");
                        return;
                    }
                    IntegrityManager integrityManager = IntegrityManagerFactory.create(getContext());""",
        "LoginActivity.java stub Play Integrity strictly under max-anonymity",
        superseded_marker='if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() || org.colgram.core.ColgramConfig.isCloakEnabled()) {\n                        resendCodeFromSafetyNet(params, res, "PLAYINTEGRITY_UNAVAILABLE");',
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """            settings.allow_app_hash = settings.allow_firebase = PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices();""",
            """            settings.allow_app_hash = settings.allow_firebase = !(org.colgram.core.ColgramConfig.isCloakEnabled() || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) && PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices();""",
        ],
        """            settings.allow_app_hash = settings.allow_firebase = !org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() && PushListenerController.GooglePushListenerServiceProvider.INSTANCE.hasServices();""",
        "LoginActivity.java disable allow_firebase strictly under max-anonymity",
    )

    net_mon = os.path.join(
        repo_path, "TMessagesProj_Modules", "webrtc", "src", "main", "java", "org", "webrtc", "NetworkMonitorAutoDetect.java"
    )
    if not os.path.isfile(net_mon):
        net_mon = os.path.join(
            repo_path, "TMessagesProj", "src", "main", "java", "org", "webrtc", "NetworkMonitorAutoDetect.java"
        )
    _patch_eol_variants(
        eol_patch_fn,
        net_mon,
        [
            """        if (wifiInfo != null) {
          final String ssid = wifiInfo.getSSID();"""
        ],
        """        if (wifiInfo != null) {
          if (org.colgram.core.ColgramConfig.isCloakEnabled() || org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            return "";
          }
          final String ssid = wifiInfo.getSSID();""",
        "NetworkMonitorAutoDetect.java scrub Wi-Fi SSID when cloaked",
    )

    # 15. ExoPlayer ExtendedDefaultDataSource* + BotWebViewContainer: proxy routing, UA cloak, and proxy queue.
    ext_factory = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "secretmedia", "ExtendedDefaultDataSourceFactory.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        ext_factory,
        [
            """        this(context, listener, new DefaultHttpDataSource.Factory()
                .setUserAgent(userAgent)
                .setTransferListener(listener)
                .setAllowCrossProtocolRedirects(true));"""
        ],
        """        this(context, listener, new DefaultHttpDataSource.Factory()
                .setUserAgent(org.colgram.core.ColgramConfig.isCloakEnabled() ? org.colgram.core.ColgramPolymorphicStealth.pickBrowserUserAgent() : userAgent)
                .setTransferListener(listener)
                .setAllowCrossProtocolRedirects(true));""",
        "ExtendedDefaultDataSourceFactory.java cloak ExoPlayer User-Agent",
    )
    ext_ds = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "secretmedia", "ExtendedDefaultDataSource.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        ext_ds,
        [
            """            new DefaultHttpDataSource.Factory()
                .setUserAgent(userAgent)"""
        ],
        """            new DefaultHttpDataSource.Factory()
                .setUserAgent(org.colgram.core.ColgramConfig.isCloakEnabled() ? org.colgram.core.ColgramPolymorphicStealth.pickBrowserUserAgent() : userAgent)""",
        "ExtendedDefaultDataSource.java cloak ExoPlayer User-Agent",
    )
    _patch_eol_variants(
        eol_patch_fn,
        ext_ds,
        [
            """        } else if (SCHEME_RAW.equals(scheme)) {
            dataSource = getRawResourceDataSource();
        } else if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()
                        || org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                        || org.telegram.ui.ColgramBrowserRoutes.mode() != org.telegram.ui.ColgramBrowserRoutes.Mode.DIRECT)) {
            dataSource = getColgramHttpDataSource();
        } else if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()
                        || org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                        || org.telegram.ui.ColgramBrowserRoutes.mode() != org.colgram.core.ColgramBrowserRoutePolicy.Mode.CURRENT)) {
            dataSource = getColgramHttpDataSource();
        } else {
            dataSource = baseDataSource;
        }
        // Open the source and return.
        return dataSource.open(dataSpec);""",
            """        } else if (SCHEME_RAW.equals(scheme)) {
            dataSource = getRawResourceDataSource();
        } else if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()
                        || org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                        || org.telegram.ui.ColgramBrowserRoutes.mode() != org.telegram.ui.ColgramBrowserRoutes.Mode.DIRECT)) {
            dataSource = getColgramHttpDataSource();
        } else {
            dataSource = baseDataSource;
        }
        // Open the source and return.
        return dataSource.open(dataSpec);""",
            """        } else if (SCHEME_RAW.equals(scheme)) {
            dataSource = getRawResourceDataSource();
        } else {
            dataSource = baseDataSource;
        }
        // Open the source and return.
        return dataSource.open(dataSpec);""",
        ],
        """        } else if (SCHEME_RAW.equals(scheme)) {
            dataSource = getRawResourceDataSource();
        } else if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()
                        || org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                        || org.telegram.ui.ColgramBrowserRoutes.mode() != org.colgram.core.ColgramBrowserRoutePolicy.Mode.CURRENT)) {
            dataSource = getColgramHttpDataSource();
        } else {
            dataSource = baseDataSource;
        }
        // Open the source and return.
        return dataSource.open(dataSpec);""",
        "ExtendedDefaultDataSource.java route ExoPlayer HTTP(S) through ColgramBrowserRoutes proxy",
    )
    if os.path.isfile(ext_ds):
        with open(ext_ds, "r", encoding="utf-8", errors="ignore") as _ds_f:
            _ds_raw = _ds_f.read()
        if _ds_raw.count("private DataSource getColgramHttpDataSource()") > 1:
            _ds_block_re = re.compile(
                r'\r?\n    private @Nullable DataSource colgramHttpDataSource;\r?\n\r?\n    private DataSource getColgramHttpDataSource\(\) \{[\s\S]*?return colgramHttpDataSource;\r?\n    \}'
            )
            _first_m = _ds_block_re.search(_ds_raw)
            if _first_m is not None:
                _tail_dedup, _tail_n = _ds_block_re.subn("", _ds_raw[_first_m.end():], count=1)
                if _tail_n > 0:
                    with open(ext_ds, "w", encoding="utf-8", newline="") as _ds_f:
                        _ds_f.write(_ds_raw[:_first_m.end()] + _tail_dedup)
    _patch_eol_variants(
        eol_patch_fn,
        ext_ds,
        [
            """    private @Nullable DataSource rawResourceDataSource;
    private @Nullable DataSource colgramHttpDataSource;

    private DataSource getColgramHttpDataSource() {
        if (colgramHttpDataSource == null) {
            colgramHttpDataSource = new DataSource() {
                private java.net.HttpURLConnection conn;
                private java.io.InputStream in;
                private Uri activeUri;
                private DataSpec activeSpec;

                @Override
                public void addTransferListener(TransferListener transferListener) {
                    // Tracked via outer ExtendedDefaultDataSource listeners
                }

                @Override
                public long open(DataSpec spec) throws IOException {
                    activeSpec = spec;
                    String cur = spec.uri.toString();
                    for (int redirects = 0; redirects < 6; redirects++) {
                        java.net.URLConnection rawConn = org.telegram.ui.ColgramBrowserRoutes.openConnection(new java.net.URL(cur));
                        if (!(rawConn instanceof java.net.HttpURLConnection)) {
                            throw new IOException("Expected HttpURLConnection");
                        }
                        java.net.HttpURLConnection c = (java.net.HttpURLConnection) rawConn;
                        c.setConnectTimeout(10000);
                        c.setReadTimeout(15000);
                        c.setInstanceFollowRedirects(false);
                        c.setRequestProperty("User-Agent", org.colgram.core.ColgramPolymorphicStealth.pickBrowserUserAgent());
                        for (Map.Entry<String, String> e : spec.httpRequestHeaders.entrySet()) {
                            c.setRequestProperty(e.getKey(), e.getValue());
                        }
                        if (spec.position > 0 || spec.length != -1) {
                            String range = "bytes=" + spec.position + "-";
                            if (spec.length != -1) {
                                range += (spec.position + spec.length - 1);
                            }
                            c.setRequestProperty("Range", range);
                        }
                        int code = c.getResponseCode();
                        if (code >= 300 && code < 400) {
                            String loc = c.getHeaderField("Location");
                            c.disconnect();
                            if (loc == null || loc.isEmpty()) throw new IOException("Redirect without Location");
                            cur = new java.net.URL(new java.net.URL(cur), loc).toString();
                            continue;
                        }
                        if (code < 200 || code >= 300) {
                            c.disconnect();
                            throw new IOException("HTTP response code " + code);
                        }
                        conn = c;
                        activeUri = Uri.parse(cur);
                        in = c.getInputStream();
                        for (int i = 0; i < transferListeners.size(); i++) {
                            transferListeners.get(i).onTransferInitializing(this, spec, true);
                            transferListeners.get(i).onTransferStart(this, spec, true);
                        }
                        long len = c.getContentLengthLong();
                        return spec.length != -1 ? spec.length : (len >= 0 ? len : -1L);
                    }
                    throw new IOException("Too many redirects");
                }

                @Override
                public int read(byte[] buffer, int offset, int readLength) throws IOException {
                    if (readLength == 0) return 0;
                    if (in == null) return -1;
                    int n = in.read(buffer, offset, readLength);
                    if (n > 0 && activeSpec != null) {
                        for (int i = 0; i < transferListeners.size(); i++) {
                            transferListeners.get(i).onBytesTransferred(this, activeSpec, true, n);
                        }
                    }
                    return n;
                }

                @Override
                public @Nullable Uri getUri() {
                    return activeUri;
                }

                @Override
                public Map<String, List<String>> getResponseHeaders() {
                    return conn != null ? conn.getHeaderFields() : Collections.emptyMap();
                }

                @Override
                public void close() throws IOException {
                    try {
                        if (in != null) in.close();
                    } finally {
                        in = null;
                        if (conn != null) {
                            conn.disconnect();
                            conn = null;
                        }
                        if (activeSpec != null) {
                            for (int i = 0; i < transferListeners.size(); i++) {
                                transferListeners.get(i).onTransferEnd(this, activeSpec, true);
                            }
                            activeSpec = null;
                        }
                        activeUri = null;
                    }
                }
            };
        }
        return colgramHttpDataSource;
    }""",
            """    private @Nullable DataSource rawResourceDataSource;"""
        ],
        """    private @Nullable DataSource rawResourceDataSource;
    private @Nullable DataSource colgramHttpDataSource;

    private DataSource getColgramHttpDataSource() {
        if (colgramHttpDataSource == null) {
            colgramHttpDataSource = new DataSource() {
                private java.net.HttpURLConnection conn;
                private java.io.InputStream in;
                private Uri activeUri;
                private DataSpec activeSpec;

                @Override
                public void addTransferListener(TransferListener transferListener) {
                    // Tracked via outer ExtendedDefaultDataSource listeners
                }

                @Override
                public long open(DataSpec spec) throws IOException {
                    activeSpec = spec;
                    String cur = spec.uri.toString();
                    for (int redirects = 0; redirects < 6; redirects++) {
                        java.net.URLConnection rawConn = org.telegram.ui.ColgramBrowserRoutes.openConnection(new java.net.URL(cur));
                        if (!(rawConn instanceof java.net.HttpURLConnection)) {
                            throw new IOException("Expected HttpURLConnection");
                        }
                        java.net.HttpURLConnection c = (java.net.HttpURLConnection) rawConn;
                        boolean colgramHandedOff = false;
                        try {
                            c.setConnectTimeout(10000);
                            c.setReadTimeout(15000);
                            c.setInstanceFollowRedirects(false);
                            boolean hasCallerUa = false;
                            for (Map.Entry<String, String> e : spec.httpRequestHeaders.entrySet()) {
                                if ("user-agent".equalsIgnoreCase(e.getKey())) {
                                    hasCallerUa = true;
                                }
                                c.setRequestProperty(e.getKey(), e.getValue());
                            }
                            if (!hasCallerUa) {
                                c.setRequestProperty("User-Agent", org.colgram.core.ColgramPolymorphicStealth.pickBrowserUserAgent());
                            }
                            if (spec.position > 0 || spec.length != -1) {
                                String range = "bytes=" + spec.position + "-";
                                if (spec.length != -1) {
                                    range += (spec.position + spec.length - 1);
                                }
                                c.setRequestProperty("Range", range);
                            }
                            int code = c.getResponseCode();
                            if (code >= 300 && code < 400) {
                                String loc = c.getHeaderField("Location");
                                if (loc == null || loc.isEmpty()) throw new IOException("Redirect without Location");
                                cur = new java.net.URL(new java.net.URL(cur), loc).toString();
                                continue;
                            }
                            if (code < 200 || code >= 300) {
                                throw new IOException("HTTP response code " + code);
                            }
                            conn = c;
                            activeUri = Uri.parse(cur);
                            in = c.getInputStream();
                            colgramHandedOff = true;
                            for (int i = 0; i < transferListeners.size(); i++) {
                                transferListeners.get(i).onTransferInitializing(this, spec, true);
                                transferListeners.get(i).onTransferStart(this, spec, true);
                            }
                            long len = c.getContentLengthLong();
                            return spec.length != -1 ? spec.length : (len >= 0 ? len : -1L);
                        } finally {
                            if (!colgramHandedOff) {
                                c.disconnect();
                            }
                        }
                    }
                    throw new IOException("Too many redirects");
                }

                @Override
                public int read(byte[] buffer, int offset, int readLength) throws IOException {
                    if (readLength == 0) return 0;
                    if (in == null) return -1;
                    int n = in.read(buffer, offset, readLength);
                    if (n > 0 && activeSpec != null) {
                        for (int i = 0; i < transferListeners.size(); i++) {
                            transferListeners.get(i).onBytesTransferred(this, activeSpec, true, n);
                        }
                    }
                    return n;
                }

                @Override
                public @Nullable Uri getUri() {
                    return activeUri;
                }

                @Override
                public Map<String, List<String>> getResponseHeaders() {
                    return conn != null ? conn.getHeaderFields() : Collections.emptyMap();
                }

                @Override
                public void close() throws IOException {
                    try {
                        if (in != null) in.close();
                    } finally {
                        in = null;
                        if (conn != null) {
                            conn.disconnect();
                            conn = null;
                        }
                        if (activeSpec != null) {
                            for (int i = 0; i < transferListeners.size(); i++) {
                                transferListeners.get(i).onTransferEnd(this, activeSpec, true);
                            }
                            activeSpec = null;
                        }
                        activeUri = null;
                    }
                }
            };
        }
        return colgramHttpDataSource;
    }""",
        "ExtendedDefaultDataSource.java add ColgramBrowserRoutes proxy HTTP DataSource",
    )

    bot_web = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "web", "BotWebViewContainer.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        bot_web,
        [
            """            url = tonsite2magic(url);
            currentUrl = url;
            d("loadUrl " + url);
            super.loadUrl(url);
            if (botWebViewContainer != null) {
                botWebViewContainer.onURLChanged(dangerousUrl ? urlFallback : url, !canGoBack(), !canGoForward());
            }
        }

        @Override
        public void loadUrl(@NonNull String url, @NonNull Map<String, String> additionalHttpHeaders) {
            if (currentSheet != null) {
                currentSheet.dismiss();
                currentSheet = null;
            }
            final String ourl = url;
            checkCachedMetaProperties(url);
            openedByUrl = url;
            url = tonsite2magic(url);
            currentUrl = url;
            d("loadUrl " + url + " " + additionalHttpHeaders);
            super.loadUrl(url, additionalHttpHeaders);
            if (botWebViewContainer != null) {
                botWebViewContainer.onURLChanged(dangerousUrl ? urlFallback : url, !canGoBack(), !canGoForward());
            }
        }

        public void loadUrl(String url, WebMetadataCache.WebMetadata meta) {
            if (currentSheet != null) {
                currentSheet.dismiss();
                currentSheet = null;
            }
            final String ourl = url;
            applyCachedMeta(meta);
            openedByUrl = url;
            url = tonsite2magic(url);
            currentUrl = url;
            d("loadUrl " + url + " with cached meta");
            super.loadUrl(url);"""
        ],
        """            url = tonsite2magic(url);
            currentUrl = url;
            d("loadUrl " + url);
            final String colgramUrl1 = url;
            org.telegram.ui.ColgramBrowserRoutes.whenProxyReady(this, () -> colgramSuperLoadUrl(colgramUrl1, null));
            if (botWebViewContainer != null) {
                botWebViewContainer.onURLChanged(dangerousUrl ? urlFallback : url, !canGoBack(), !canGoForward());
            }
        }

        private void colgramSuperLoadUrl(String url, Map<String, String> headers) {
            if (headers != null) {
                super.loadUrl(url, headers);
            } else {
                super.loadUrl(url);
            }
        }

        @Override
        public void loadUrl(@NonNull String url, @NonNull Map<String, String> additionalHttpHeaders) {
            if (currentSheet != null) {
                currentSheet.dismiss();
                currentSheet = null;
            }
            final String ourl = url;
            checkCachedMetaProperties(url);
            openedByUrl = url;
            url = tonsite2magic(url);
            currentUrl = url;
            d("loadUrl " + url + " " + additionalHttpHeaders);
            final String colgramUrl2 = url;
            final Map<String, String> colgramHdrs2 = new java.util.HashMap<>(additionalHttpHeaders);
            org.telegram.ui.ColgramBrowserRoutes.whenProxyReady(this, () -> colgramSuperLoadUrl(colgramUrl2, colgramHdrs2));
            if (botWebViewContainer != null) {
                botWebViewContainer.onURLChanged(dangerousUrl ? urlFallback : url, !canGoBack(), !canGoForward());
            }
        }

        public void loadUrl(String url, WebMetadataCache.WebMetadata meta) {
            if (currentSheet != null) {
                currentSheet.dismiss();
                currentSheet = null;
            }
            final String ourl = url;
            applyCachedMeta(meta);
            openedByUrl = url;
            url = tonsite2magic(url);
            currentUrl = url;
            d("loadUrl " + url + " with cached meta");
            final String colgramUrl3 = url;
            org.telegram.ui.ColgramBrowserRoutes.whenProxyReady(this, () -> colgramSuperLoadUrl(colgramUrl3, null));""",
        "BotWebViewContainer.java gate loadUrl on ColgramBrowserRoutes proxy readiness",
    )

    # 18. SharedConfig & LaunchActivity: sync ColgramProxyManager when Telegram clears proxy & harden LaunchActivity onResume FGS start.
    shared_cfg = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "SharedConfig.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        shared_cfg,
        [
            """            if (enabled) {
                ConnectionsManager.setProxySettings(false, null);
            }"""
        ],
        """            if (enabled) {
                ConnectionsManager.setProxySettings(false, null);
                org.colgram.core.ColgramProxyManager.onTelegramProxyCleared();
            }""",
        "SharedConfig.java notify ColgramProxyManager on deleteProxy",
    )

    _patch_eol_variants(
        eol_patch_fn,
        launch_act,
        [
            """                        ConnectionsManager.setProxySettings(false, null);
                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);"""
        ],
        """                        ConnectionsManager.setProxySettings(false, null);
                        org.colgram.core.ColgramProxyManager.onTelegramProxyCleared();
                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);""",
        "LaunchActivity.java notify ColgramProxyManager on proxyErrorDialog dismiss",
    )
    _patch_eol_variants(
        eol_patch_fn,
        launch_act,
        [
            """        if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {
            try {
                org.colgram.core.ColgramForegroundService.start(this);
                org.colgram.core.ColgramForegroundService.scheduleDozeKeepalive(this);
            } catch (Throwable ignored) {}
            AndroidUtilities.runOnUIThread(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    org.colgram.core.ColgramPowerGuard.offerBatteryExemptionOnce(LaunchActivity.this);
                }
            }, 3000L);
        }""",
            """        if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {
            org.colgram.core.ColgramForegroundService.start(this);
            org.colgram.core.ColgramForegroundService.scheduleDozeKeepalive(this);
            AndroidUtilities.runOnUIThread(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    org.colgram.core.ColgramPowerGuard.offerBatteryExemptionOnce(LaunchActivity.this);
                }
            }, 3000L);
        }""",
            """        if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {
            org.colgram.core.ColgramForegroundService.start(this);
            org.colgram.core.ColgramForegroundService.scheduleDozeKeepalive(this);
        }""",
            """        if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {
            try {
                org.colgram.core.ColgramForegroundService.start(this);
                org.colgram.core.ColgramForegroundService.scheduleDozeKeepalive(this);
            } catch (Throwable ignored) {}
        }""",
        ],
        """        if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {
            try {
                org.colgram.core.ColgramForegroundService.start(this);
                org.colgram.core.ColgramForegroundService.scheduleDozeKeepalive(this);
            } catch (Throwable ignored) {}
        }""",
        "LaunchActivity.java remove post-launch battery prompt and guard ColgramForegroundService start",
    )

    dialogs_act = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "DialogsActivity.java"
    )
    if os.path.exists(dialogs_act):
        _patch_eol_variants(
            eol_patch_fn,
            dialogs_act,
            [
                "        } else if (!onlySelect && folderId == 0 && communityId == 0 && XiaomiUtilities.isMIUI() && !XiaomiUtilities.isCustomPermissionGranted(XiaomiUtilities.OP_SHOW_WHEN_LOCKED)) {"
            ],
            "        } else if (false && !onlySelect && folderId == 0 && communityId == 0 && XiaomiUtilities.isMIUI() && !XiaomiUtilities.isCustomPermissionGranted(XiaomiUtilities.OP_SHOW_WHEN_LOCKED)) {",
            "DialogsActivity.java suppress MIUI lockscreen prompt on resume",
        )
        _patch_eol_variants(
            eol_patch_fn,
            dialogs_act,
            [
                "        } else if (folderId == 0 && communityId == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !notificationManager.canUseFullScreenIntent()) {"
            ],
            "        } else if (false && folderId == 0 && communityId == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !notificationManager.canUseFullScreenIntent()) {",
            "DialogsActivity.java suppress Android 14 FSI lockscreen prompt on resume",
        )

    # 19. ProxyListActivity: await prior VPN teardown before System DPI start, surface redacted failures in status/HUD, and wire colgramDpiRow tap.
    proxy_act = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ProxyListActivity.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """    private String colgramSystemDpiStatus() {
        Context ctx = getContext();
        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(ctx);
        if ("running".equals(st)) {
            return "Активен для всего телефона (SNI-разрез + DoH + QUIC-блок)";
        }
        if ("starting".equals(st) || colgramSystemDpiPending) {
            return "Запуск системного локального обхода…";
        }
        return "YouTube, Discord, браузеры и звонки • без внешнего VPN";
    }"""
        ],
        """    private String colgramSystemDpiStatus() {
        Context ctx = getContext();
        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(ctx);
        if ("running".equals(st)) {
            return "Активен для всего телефона (SNI-разрез + DoH + QUIC-блок)";
        }
        if ("starting".equals(st) || colgramSystemDpiPending) {
            return "Запуск системного локального обхода…";
        }
        if ("failed".equals(st)) {
            String err = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(ctx);
            return (err != null && !err.isEmpty())
                    ? ("Ошибка запуска (" + err + ") · нажмите для повтора")
                    : "Не удалось запустить · нажмите для повтора";
        }
        return "YouTube, Discord, браузеры и звонки • без внешнего VPN";
    }""",
        "ProxyListActivity.java surface failed status in colgramSystemDpiStatus",
        superseded_marker="// COLGRAM_CG34_SYSVPN_FORCE_STOP = 1",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """    private void startSystemDpiNow(Context app) {
        colgramSystemDpiPending = true;
        org.colgram.core.ColgramRouteEpoch.next();
        refreshWarpState();
        warpOperations.execute(() -> {
            String err = null;
            try {
                org.colgram.core.ColgramCallSocksTunnel.startSystemDpi(app);
            } catch (Throwable t) {
                err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            }
            final String finalErr = err;
            AndroidUtilities.runOnUIThread(() -> {
                colgramSystemDpiPending = false;
                if (finalErr != null && getContext() != null) {
                    android.widget.Toast.makeText(getContext(), "Локальный обход: " + finalErr, android.widget.Toast.LENGTH_LONG).show();
                }
                refreshWarpState();
            });
        });
    }"""
        ],
        """    private void startSystemDpiNow(Context app) {
        colgramSystemDpiPending = true;
        org.colgram.core.ColgramRouteEpoch.next();
        refreshWarpState();
        warpOperations.execute(() -> {
            String err = null;
            try {
                if (!org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 3000L)) {
                    err = "VPN_TEARDOWN_TIMEOUT";
                } else {
                    org.colgram.core.ColgramCallSocksTunnel.startSystemDpi(app);
                    for (int i = 0; i < 40; i++) {
                        String curSt = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);
                        if (!"starting".equals(curSt)) {
                            if ("failed".equals(curSt) || !"running".equals(curSt)) {
                                String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);
                                err = (last != null && !last.isEmpty()) ? last : ("VPN_" + curSt);
                            }
                            break;
                        }
                        try { Thread.sleep(75L); } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if (err == null && "starting".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app))) {
                        String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);
                        if (last != null && !last.isEmpty()) {
                            err = last;
                        }
                    }
                }
            } catch (Throwable t) {
                String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);
                err = (last != null && !last.isEmpty()) ? last : t.getClass().getSimpleName();
            }
            final String finalErr = err;
            AndroidUtilities.runOnUIThread(() -> {
                colgramSystemDpiPending = false;
                if (finalErr != null && getContext() != null) {
                    ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info, "Локальный обход: " + finalErr, true);
                }
                refreshWarpState();
            });
        });
    }""",
        "ProxyListActivity.java await VPN teardown and surface System-DPI errors",
        superseded_marker="// colgram-cg54-sysdpi-nonblocking-poll",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            "    private void colgramShowSourceDiagnostics() {"
        ],
        """    private void colgramShowStrictL3RecoverySheet() {
        android.app.Activity act = getParentActivity();
        if (isFinishing() || act == null || act.isFinishing() || act.isDestroyed()
                || (visibleDialog != null && visibleDialog.isShowing())) return;
        boolean rescueAllowed = org.colgram.core.ColgramDpiBypass.isInternalL3RelayRescueAllowed();
        String msg = !rescueAllowed
                ? ColgramSubscriptionControls.label(
                        "Мобильный оператор блокирует прямые соединения с Telegram (TCP SYN). В режиме максимальной приватности автопоиск сторонних L3-мостов отключён.\\n\\nВключите встроенный Cloudflare WARP или выберите прокси / VPN.",
                        "Mobile carrier blocks direct TCP SYN to Telegram. Auto-search for third-party L3 relays is disabled in Max Anonymity mode.\\n\\nEnable Cloudflare WARP or pick a proxy / VPN.")
                : ColgramSubscriptionControls.label(
                        "Мобильный оператор блокирует прямые соединения с Telegram (TCP SYN), а доступные L3-мосты не отвечают.\\n\\nВключите встроенный Cloudflare WARP или выберите рабочий прокси.",
                        "Mobile carrier blocks direct TCP SYN to Telegram and reachable L3 relays are unavailable.\\n\\nEnable Cloudflare WARP or pick a working proxy.");
        ColgramUiKit.showInfoSheet(
                act,
                getResourceProvider(),
                R.drawable.outline_shield_plain_24,
                ColgramSubscriptionControls.label("Оператор блокирует Telegram (TCP SYN)", "Carrier blocks Telegram (TCP SYN)"),
                msg,
                ColgramSubscriptionControls.label("Включить Cloudflare WARP", "Enable Cloudflare WARP"),
                this::startWarpFromProxyScreen,
                ColgramSubscriptionControls.label("Выбрать прокси", "Select proxy"),
                () -> org.colgram.core.ColgramProxyManager.selectPublicProxy(getContext()),
                false
        );
    }

    private void colgramShowSourceDiagnostics() {""",
        "ProxyListActivity.java add colgramShowStrictL3RecoverySheet()",
    )
    _pa_txt_hero = ""
    if os.path.exists(proxy_act):
        with open(proxy_act, "r", encoding="utf-8", errors="ignore") as _pf:
            _pa_txt_hero = _pf.read()
    if "COLGRAM_CG41_HERO_EXTERNAL_VPN" not in _pa_txt_hero:
        _patch_eol_variants(
            eol_patch_fn,
            proxy_act,
            [
                """                case VIEW_TYPE_COLGRAM_HERO: {
                    ColgramMenuChrome.HeroBannerCell hero = (ColgramMenuChrome.HeroBannerCell) holder.itemView;
                    boolean warpUp = org.colgram.core.ColgramConfig.isWarpEnabled()
                            && org.colgram.core.ColgramWarpTunnel.isConnected();
                    boolean l3CascadeActive = org.colgram.core.ColgramDpiBypass.isL3RelayCascadeActive();
                    boolean l3StrictDetected = org.colgram.core.ColgramDpiBypass.isStrictL3WhitelistDetected();
                    boolean wsReady = !l3StrictDetected
                            && (org.colgram.core.ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork()
                                    || org.colgram.core.ColgramDpiBypass.bytesFromTarget() > 0);
                    boolean subUp = colgramSubscription.canDisconnect();
                    int accent;
                    int badgeIcon;
                    String pill;
                    String subtitle;
                    if (warpUp) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        pill = "WARP";
                        subtitle = "Cloudflare WARP активен поверх локального слоя";
                    } else if (subUp) {
                        accent = ColgramMenuChrome.COLOR_CYAN;
                        badgeIcon = R.drawable.settings_data;
                        pill = "VPN";
                        subtitle = colgramSubscription.statusLine();
                    } else if (useProxySettings && SharedConfig.currentProxy != null) {
                        accent = ColgramMenuChrome.COLOR_BLUE;
                        badgeIcon = R.drawable.outline_shield_check;
                        pill = "ПРОКСИ";
                        String st = org.colgram.core.ColgramProxyManager.getProxySelectionStatus();
                        subtitle = android.text.TextUtils.isEmpty(st)
                                ? SharedConfig.currentProxy.settings.getAddress() + ":"
                                        + SharedConfig.currentProxy.settings.getPort()
                                : st;
                    } else if (l3CascadeActive) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        pill = "L3 · АКТИВ";
                        subtitle = org.colgram.core.ColgramDpiBypass.upstreamStatus();
                    } else if (l3StrictDetected) {
                        boolean l3Exhausted = org.colgram.core.ColgramDpiBypass.isL3SearchExhausted();
                        accent = l3Exhausted ? ColgramMenuChrome.COLOR_CRIMSON : ColgramMenuChrome.COLOR_AMBER;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        pill = l3Exhausted ? "L3 · WARP/VPN" : "L3 · ПОИСК";
                        subtitle = org.colgram.core.ColgramDpiBypass.upstreamStatus();
                    } else if (wsReady) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        pill = "WSS · ОК";
                        subtitle = "Локальный обход без сторонних серверов";
                    } else {
                        accent = ColgramMenuChrome.COLOR_CRIMSON;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        pill = org.colgram.core.ColgramDpiBypass.isBound() ? "ЛОКАЛЬНЫЙ" : "ОЖИДАНИЕ";
                        subtitle = colgramDpiStatus();
                    }
                    String portChip = org.colgram.core.ColgramDpiBypass.isBound()
                            ? "127.0.0.1:" + org.colgram.core.ColgramDpiBypass.activePort() : "Сокет выключен";
                    String dohChip = org.colgram.core.ColgramConfig.isDohEnabled() ? "DoH: ВКЛ" : "DoH: ВЫКЛ";
                    String secChip = org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                            ? "Шифрование: MAX" : "Обычный режим";
                    hero.bind(badgeIcon, accent, "Colgram • Сеть и обход", subtitle, pill, portChip, dohChip, secChip);
                    break;
                }""",
            """                case VIEW_TYPE_COLGRAM_HERO: {
                    ColgramMenuChrome.HeroBannerCell hero = (ColgramMenuChrome.HeroBannerCell) holder.itemView;
                    boolean warpUp = org.colgram.core.ColgramConfig.isWarpEnabled()
                            && org.colgram.core.ColgramWarpTunnel.isConnected();
                    boolean l3CascadeActive = org.colgram.core.ColgramDpiBypass.isL3RelayCascadeActive();
                    boolean l3StrictDetected = org.colgram.core.ColgramDpiBypass.isStrictL3WhitelistDetected();
                    boolean wsReady = !l3StrictDetected
                            && (org.colgram.core.ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork()
                                    || org.colgram.core.ColgramDpiBypass.bytesFromTarget() > 0);
                    boolean subUp = colgramSubscription.canDisconnect();
                    int accent;
                    int badgeIcon;
                    String pill;
                    String subtitle;
                    if (warpUp) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        pill = "WARP";
                        subtitle = "Cloudflare WARP активен поверх локального слоя";
                    } else if (subUp) {
                        accent = ColgramMenuChrome.COLOR_CYAN;
                        badgeIcon = R.drawable.settings_data;
                        pill = "VPN";
                        subtitle = colgramSubscription.statusLine();
                    } else if (useProxySettings && SharedConfig.currentProxy != null) {
                        accent = ColgramMenuChrome.COLOR_BLUE;
                        badgeIcon = R.drawable.outline_shield_check;
                        pill = "ПРОКСИ";
                        String st = org.colgram.core.ColgramProxyManager.getProxySelectionStatus();
                        subtitle = android.text.TextUtils.isEmpty(st)
                                ? SharedConfig.currentProxy.settings.getAddress() + ":"
                                        + SharedConfig.currentProxy.settings.getPort()
                                : st;
                    } else if (l3CascadeActive) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        pill = "L3 · АКТИВ";
                        subtitle = org.colgram.core.ColgramDpiBypass.upstreamStatus();
                    } else if (l3StrictDetected) {
                        accent = ColgramMenuChrome.COLOR_AMBER;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        pill = "L3 · ПОИСК";
                        subtitle = org.colgram.core.ColgramDpiBypass.upstreamStatus();
                    } else if (wsReady) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        pill = "WSS · ОК";
                        subtitle = "Локальный обход без сторонних серверов";
                    } else {
                        accent = ColgramMenuChrome.COLOR_CRIMSON;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        pill = org.colgram.core.ColgramDpiBypass.isBound() ? "ЛОКАЛЬНЫЙ" : "ОЖИДАНИЕ";
                        subtitle = colgramDpiStatus();
                    }
                    String portChip = org.colgram.core.ColgramDpiBypass.isBound()
                            ? "127.0.0.1:" + org.colgram.core.ColgramDpiBypass.activePort() : "Сокет выключен";
                    String dohChip = org.colgram.core.ColgramConfig.isDohEnabled() ? "DoH: ВКЛ" : "DoH: ВЫКЛ";
                    String secChip = org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                            ? "Шифрование: MAX" : "Обычный режим";
                    hero.bind(badgeIcon, accent, "Colgram • Сеть и обход", subtitle, pill, portChip, dohChip, secChip);
                    break;
                }""",
        ],
        """                case VIEW_TYPE_COLGRAM_HERO: {
                    ColgramMenuChrome.HeroBannerCell hero = (ColgramMenuChrome.HeroBannerCell) holder.itemView;
                    boolean warpUp = org.colgram.core.ColgramConfig.isWarpEnabled()
                            && org.colgram.core.ColgramWarpTunnel.isConnected();
                    boolean sysWideUp = colgramSystemDpiPending
                            || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiStartingOrRunning(getContext());
                    boolean l3CascadeActive = org.colgram.core.ColgramDpiBypass.isL3RelayCascadeActive();
                    boolean l3StrictDetected = org.colgram.core.ColgramDpiBypass.isStrictL3WhitelistDetected();
                    boolean l3Exhausted = l3StrictDetected && org.colgram.core.ColgramDpiBypass.isL3SearchExhausted();
                    boolean subUp = colgramSubscription.canDisconnect();
                    boolean userProxyUp = useProxySettings && SharedConfig.currentProxy != null;
                    String pill = org.colgram.core.ColgramDpiBypass.unifiedUserStatus(
                            sysWideUp, subUp, warpUp, userProxyUp);
                    int accent;
                    int badgeIcon;
                    String subtitle;
                    if (warpUp) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        subtitle = "Cloudflare WARP активен поверх локального слоя";
                    } else if (subUp) {
                        accent = ColgramMenuChrome.COLOR_CYAN;
                        badgeIcon = R.drawable.settings_data;
                        subtitle = colgramSubscription.statusLine();
                    } else if (userProxyUp) {
                        accent = ColgramMenuChrome.COLOR_BLUE;
                        badgeIcon = R.drawable.outline_shield_check;
                        String st = org.colgram.core.ColgramProxyManager.getProxySelectionStatus();
                        subtitle = android.text.TextUtils.isEmpty(st)
                                ? SharedConfig.currentProxy.settings.getAddress() + ":"
                                        + SharedConfig.currentProxy.settings.getPort()
                                : st;
                    } else if (sysWideUp) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        subtitle = colgramSystemDpiStatus();
                    } else if (l3CascadeActive) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        subtitle = "Резервный канал обхода активен";
                    } else if (l3Exhausted) {
                        accent = ColgramMenuChrome.COLOR_CRIMSON;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        subtitle = "Оператор блокирует прямое подключение · включите WARP или VPN";
                    } else if (l3StrictDetected) {
                        accent = ColgramMenuChrome.COLOR_AMBER;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        subtitle = "Подбираем резервный маршрут подключения…";
                    } else if ("АКТИВЕН".equals(pill)) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        subtitle = "Локальный обход без сторонних серверов";
                    } else {
                        accent = org.colgram.core.ColgramDpiBypass.isBound()
                                ? ColgramMenuChrome.COLOR_AMBER : ColgramMenuChrome.COLOR_CRIMSON;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        subtitle = colgramDpiStatus();
                    }
                    String portChip = org.colgram.core.ColgramDpiBypass.isBound()
                            ? "127.0.0.1:" + org.colgram.core.ColgramDpiBypass.activePort() : "Сокет выключен";
                    String dohChip = org.colgram.core.ColgramConfig.isDohEnabled() ? "DoH: ВКЛ" : "DoH: ВЫКЛ";
                    String secChip = org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()
                            ? "Шифрование: MAX" : "Обычный режим";
                    hero.bind(badgeIcon, accent, "Универсальный обход Colgram", subtitle, pill, portChip, dohChip, secChip);
                    break;
                }""",
        "ProxyListActivity.java unify hero card with plain Russian status",
        superseded_marker="// colgram-cg51-netpulse-v2-hero",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """                    } else if (sysWideUp) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        subtitle = colgramSystemDpiStatus();
                    } else if (l3CascadeActive) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        subtitle = "Резервный канал обхода активен";
                    } else if (l3Exhausted) {
                        accent = ColgramMenuChrome.COLOR_CRIMSON;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        subtitle = "Оператор блокирует прямое подключение · включите WARP или VPN";
                    } else if (l3StrictDetected) {
                        accent = ColgramMenuChrome.COLOR_AMBER;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        subtitle = "Подбираем резервный маршрут подключения…";""",
        ],
        """                    } else if (sysWideUp) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        subtitle = colgramSystemDpiStatus();
                    } else if (org.colgram.core.ColgramConfig.isNetPulseMobileV2Enabled()) {
                        // colgram-cg51-netpulse-v2-hero
                        boolean v2Up = org.colgram.core.ColgramDpiBypass.isL3RelayCascadeActive();
                        accent = v2Up ? ColgramMenuChrome.COLOR_EMERALD : ColgramMenuChrome.COLOR_AMBER;
                        badgeIcon = v2Up ? R.drawable.outline_shield_check : R.drawable.outline_shield_plain_24;
                        subtitle = org.colgram.core.ColgramDpiBypass.unifiedUserStatus();
                    } else if (l3CascadeActive) {
                        accent = ColgramMenuChrome.COLOR_EMERALD;
                        badgeIcon = R.drawable.outline_shield_check;
                        subtitle = "Резервный канал обхода активен";
                    } else if (l3Exhausted) {
                        accent = ColgramMenuChrome.COLOR_CRIMSON;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        subtitle = "Оператор блокирует прямое подключение · включите WARP или VPN";
                    } else if (l3StrictDetected) {
                        accent = ColgramMenuChrome.COLOR_AMBER;
                        badgeIcon = R.drawable.outline_shield_plain_24;
                        subtitle = "Подбираем резервный маршрут подключения…";""",
        "ProxyListActivity.java hero card NetPulse-Mobile V2 status (CG51)",
        superseded_marker="// colgram-cg54-hero-l3-priority",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """                    if (position == colgramDpiRow) {
                        cell.setText(ColgramSubscriptionControls.label("Локальный слой всегда включён", "Local base is always on")
                                + "\\n" + colgramDpiStatus());
                        cell.setOnClickListener(v -> {
                            org.colgram.core.ColgramProxyManager.recheckBypassListener();
                            ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info,
                                    ColgramSubscriptionControls.label("Перепроверка локального транспорта…", "Re-checking local bypass listener…"),
                                    false);
                        });
                        cell.setClickable(true);
                        cell.getTextView().setMovementMethod(null);
                        cell.getTextView().setClickable(false);
                    } else if (position == colgramBackgroundProxyRow) {""",
            """                    if (position == colgramDpiRow) {
                        cell.setText(ColgramSubscriptionControls.label("Локальный слой всегда включён", "Local base is always on")
                                + "\\n" + colgramDpiStatus());
                    } else if (position == colgramBackgroundProxyRow) {""",
        ],
        """                    if (position == colgramDpiRow) {
                        cell.setText(ColgramSubscriptionControls.label("Локальный слой всегда включён", "Local base is always on")
                                + "\\n" + colgramDpiStatus());
                        cell.setOnClickListener(v -> {
                            org.colgram.core.ColgramProxyManager.recheckBypassListener();
                            if (org.colgram.core.ColgramDpiBypass.isStrictL3WhitelistDetected()
                                    && !org.colgram.core.ColgramDpiBypass.isL3RelayCascadeActive()
                                    && org.colgram.core.ColgramDpiBypass.isL3SearchExhausted()) {
                                colgramShowStrictL3RecoverySheet();
                            } else {
                                ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info,
                                        ColgramSubscriptionControls.label("Перепроверка локального транспорта…", "Re-checking local bypass listener…"),
                                        false);
                            }
                        });
                        cell.setClickable(true);
                        cell.getTextView().setMovementMethod(null);
                        cell.getTextView().setClickable(false);
                    } else if (position == colgramBackgroundProxyRow) {""",
        "ProxyListActivity.java wire colgramDpiRow tap to recheckBypassListener() and L3 recovery sheet",
        superseded_marker="// colgram-cg58-dpi-row-external-vpn",
    )

    # CG16-A2: Smooth useProxyRow state/animation sync, zero double gaps/stray dividers,
    # proper section cards + LiveTelemetryCardView theme updates, and zero raw Toast/AlertDialog.
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            "    private int colgramSubscriptionRemoveRow = -1;"
        ],
        """    private int colgramSubscriptionRemoveRow = -1;
    private int colgramSubscriptionShadowRow = -1;""",
        "ProxyListActivity.java add colgramSubscriptionShadowRow field",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """            boolean enabled = colgramRemoteProxyEnabled();
            boolean proxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
            boolean warpDesired = org.colgram.core.ColgramConfig.isWarpEnabled();
            String proxyStatus = org.colgram.core.ColgramProxyManager.getProxySelectionStatus();
            String warpStatus = warpStatusForProxyScreen();
            String background = org.colgram.core.ColgramProxyManager.getBackgroundProxyStatus();
            String dpi = colgramDpiStatus();
            String subscription = colgramSubscription.statusLine();
            boolean subscriptionActive = colgramSubscription.canDisconnect();
            String node = colgramSubscription.nodeLabel();
            if (useProxySettings != enabled) {
                useProxySettings = enabled;
                updateRows(true);
            } else {
                boolean heroChanged = false;
                if (proxyPending != colgramLastProxyPending || !android.text.TextUtils.equals(proxyStatus, colgramLastProxyStatus)) {
                    colgramRefreshBoundRow(useProxyRow);
                    heroChanged = true;
                }"""
        ],
        """            boolean enabled = colgramRemoteProxyEnabled();
            boolean proxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
            boolean effectiveProxyOn = enabled || proxyPending;
            boolean warpDesired = org.colgram.core.ColgramConfig.isWarpEnabled();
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
                boolean heroChanged = false;
                if (proxyPending != colgramLastProxyPending || !android.text.TextUtils.equals(proxyStatus, colgramLastProxyStatus)) {
                    colgramRefreshBoundRow(useProxyRow);
                    heroChanged = true;
                }""",
        "ProxyListActivity.java stabilize colgramRouteRefresh proxyPending and subtitle",
        superseded_marker="// COLGRAM_CG36_WARP_POLL_SYNC = 1",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """    private boolean colgramRemoteProxyEnabled() {
        if (org.colgram.core.ColgramProxyManager.isDcRemapActive()) return false;
        org.colgram.core.ColgramProxyManager.ProxyItem active = org.colgram.core.ColgramProxyManager.getCurrentActiveProxy();
        return active == null ? org.colgram.core.ColgramProxyManager.isProxyEnabled(getContext()) : !active.isLocalDpi();
    }

    private void colgramRefreshBoundRow(int position) {
        if (position < 0 || listAdapter == null) return;
        if (listView != null) {
            RecyclerView.ViewHolder holder = listView.findViewHolderForAdapterPosition(position);
            if (holder != null) {
                listAdapter.onBindViewHolder(holder, position);
                holder.itemView.requestLayout();
                return;
            }
        }
        listAdapter.notifyItemChanged(position);
    }""",
            """    private boolean colgramRemoteProxyEnabled() {
        if (org.colgram.core.ColgramProxyManager.isDcRemapActive()) return false;
        org.colgram.core.ColgramProxyManager.ProxyItem active = org.colgram.core.ColgramProxyManager.getCurrentActiveProxy();
        return active == null ? org.colgram.core.ColgramProxyManager.isProxyEnabled(getContext()) : !active.isLocalDpi();
    }

    private String colgramUseProxySubtitle() {
        boolean remoteOn = colgramRemoteProxyEnabled();
        boolean pending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
        if (!remoteOn && !pending) {
            if (org.colgram.core.ColgramConfig.isWarpEnabled()) {
                return ColgramSubscriptionControls.label(
                        "Выключен · трафик через Cloudflare WARP",
                        "Off · routed via Cloudflare WARP");
            }
            if (colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())) {
                return ColgramSubscriptionControls.label(
                        "Выключен · активен системный DPI-обход",
                        "Off · System DPI bypass active");
            }
        }
        return org.colgram.core.ColgramProxyManager.getProxySelectionStatus();
    }

    private void colgramSeedLastRouteState() {
        colgramLastProxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
        colgramLastWarpDesired = org.colgram.core.ColgramConfig.isWarpEnabled();
        colgramLastProxyStatus = colgramUseProxySubtitle();
        colgramLastWarpStatus = warpStatusForProxyScreen();
        colgramLastBackgroundProxyStatus = org.colgram.core.ColgramProxyManager.getBackgroundProxyStatus();
        colgramLastDpiStatus = colgramDpiStatus();
        colgramLastSystemDpiStatus = colgramSystemDpiStatus();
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
                        boolean wantChecked = org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending;
                        checkCell.setTextAndValueAndCheck("Использовать Cloudflare WARP",
                                warpStatusForProxyScreen(), checkCell.isChecked(), true, false);
                        if (checkCell.isChecked() != wantChecked) {
                            checkCell.setChecked(wantChecked);
                        }
                        return;
                    }
                    if (colgramSystemDpiRow == position) {
                        boolean sysActive = colgramSystemDpiPending
                                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())
                                || "starting".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));
                        checkCell.setTextAndValueAndCheck("Обход для всех приложений",
                                colgramSystemDpiStatus(), checkCell.isChecked(), true, false);
                        if (checkCell.isChecked() != sysActive) {
                            checkCell.setChecked(sysActive);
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
    }""",
            """    private boolean colgramRemoteProxyEnabled() {
        if (org.colgram.core.ColgramProxyManager.isDcRemapActive()) return false;
        org.colgram.core.ColgramProxyManager.ProxyItem active = org.colgram.core.ColgramProxyManager.getCurrentActiveProxy();
        return active == null ? org.colgram.core.ColgramProxyManager.isProxyEnabled(getContext()) : !active.isLocalDpi();
    }

    private String colgramUseProxySubtitle() {
        boolean remoteOn = colgramRemoteProxyEnabled();
        boolean pending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
        if (!remoteOn && !pending) {
            if (org.colgram.core.ColgramConfig.isWarpEnabled()) {
                return ColgramSubscriptionControls.label(
                        "Выключен · трафик через Cloudflare WARP",
                        "Off · routed via Cloudflare WARP");
            }
            if (colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())) {
                return ColgramSubscriptionControls.label(
                        "Выключен · активен системный DPI-обход",
                        "Off · System DPI bypass active");
            }
        }
        return org.colgram.core.ColgramProxyManager.getProxySelectionStatus();
    }

    private void colgramSeedLastRouteState() {
        colgramLastProxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
        colgramLastWarpDesired = org.colgram.core.ColgramConfig.isWarpEnabled();
        colgramLastProxyStatus = colgramUseProxySubtitle();
        colgramLastWarpStatus = warpStatusForProxyScreen();
        colgramLastBackgroundProxyStatus = org.colgram.core.ColgramProxyManager.getBackgroundProxyStatus();
        colgramLastDpiStatus = colgramDpiStatus();
        colgramLastSystemDpiStatus = colgramSystemDpiStatus();
        colgramLastSubscriptionStatus = colgramSubscription.statusLine();
        colgramLastSubscriptionActive = colgramSubscription.canDisconnect();
        colgramLastSubscriptionNode = colgramSubscription.nodeLabel();
    }

    private void colgramRefreshBoundRow(int position) {
        if (position < 0 || listAdapter == null) return;
        if (listAdapter.getItemViewType(position) == 8) return;
        if (listView != null) {
            RecyclerView.ViewHolder holder = listView.findViewHolderForAdapterPosition(position);
            if (holder != null) {
                if (holder.itemView instanceof ColgramUiKit.LiveTelemetryCardView) {
                    return;
                }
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
                        boolean wantChecked = org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending;
                        checkCell.setTextAndValueAndCheck("Использовать Cloudflare WARP",
                                warpStatusForProxyScreen(), checkCell.isChecked(), true, false);
                        if (checkCell.isChecked() != wantChecked) {
                            checkCell.setChecked(wantChecked);
                        }
                        return;
                    }
                    if (colgramSystemDpiRow == position) {
                        boolean sysActive = colgramSystemDpiPending
                                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())
                                || "starting".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));
                        checkCell.setTextAndValueAndCheck("Обход для всех приложений",
                                colgramSystemDpiStatus(), checkCell.isChecked(), true, false);
                        if (checkCell.isChecked() != sysActive) {
                            checkCell.setChecked(sysActive);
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
    }""",
        ],
        """    private boolean colgramRemoteProxyEnabled() {
        if (org.colgram.core.ColgramProxyManager.isDcRemapActive()) return false;
        org.colgram.core.ColgramProxyManager.ProxyItem active = org.colgram.core.ColgramProxyManager.getCurrentActiveProxy();
        return active == null ? org.colgram.core.ColgramProxyManager.isProxyEnabled(getContext()) : !active.isLocalDpi();
    }

    private String colgramUseProxySubtitle() {
        boolean remoteOn = colgramRemoteProxyEnabled();
        boolean pending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
        if (!remoteOn && !pending) {
            if (org.colgram.core.ColgramConfig.isWarpEnabled()) {
                return ColgramSubscriptionControls.label(
                        "Выключен · трафик через Cloudflare WARP",
                        "Off · routed via Cloudflare WARP");
            }
            if (colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiStartingOrRunning(getContext())) {
                return ColgramSubscriptionControls.label(
                        "Выключен · активен системный DPI-обход",
                        "Off · System DPI bypass active");
            }
        }
        return org.colgram.core.ColgramProxyManager.getProxySelectionStatus();
    }

    private void colgramSeedLastRouteState() {
        colgramLastProxyPending = org.colgram.core.ColgramProxyManager.isProxySelectionPending();
        colgramLastWarpDesired = org.colgram.core.ColgramConfig.isWarpEnabled();
        colgramLastProxyStatus = colgramUseProxySubtitle();
        colgramLastWarpStatus = warpStatusForProxyScreen();
        colgramLastBackgroundProxyStatus = org.colgram.core.ColgramProxyManager.getBackgroundProxyStatus();
        colgramLastDpiStatus = colgramDpiStatus();
        colgramLastSystemDpiStatus = colgramSystemDpiStatus();
        colgramLastSubscriptionStatus = colgramSubscription.statusLine();
        colgramLastSubscriptionActive = colgramSubscription.canDisconnect();
        colgramLastSubscriptionNode = colgramSubscription.nodeLabel();
    }

    private void colgramRefreshBoundRow(int position) {
        if (position < 0 || listAdapter == null) return;
        if (listAdapter.getItemViewType(position) == 8) return;
        if (listView != null) {
            RecyclerView.ViewHolder holder = listView.findViewHolderForAdapterPosition(position);
            if (holder != null) {
                if (holder.itemView instanceof ColgramUiKit.LiveTelemetryCardView) {
                    return;
                }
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
                        boolean wantChecked = org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending;
                        checkCell.setTextAndValueAndCheck("Использовать Cloudflare WARP",
                                warpStatusForProxyScreen(), checkCell.isChecked(), true, false);
                        if (checkCell.isChecked() != wantChecked) {
                            checkCell.setChecked(wantChecked);
                        }
                        return;
                    }
                    if (colgramSystemDpiRow == position) {
                        boolean sysActive = colgramSystemDpiPending
                                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())
                                || "starting".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));
                        checkCell.setTextAndValueAndCheck("Обход для всех приложений",
                                colgramSystemDpiStatus(), checkCell.isChecked(), true, false);
                        if (checkCell.isChecked() != sysActive) {
                            checkCell.setChecked(sysActive);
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
    }""",
        "ProxyListActivity.java update bound TextCheckCell without icon/animation flicker",
        superseded_marker="// COLGRAM_CG34_SYSVPN_PAYLOAD = 1",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """    private void colgramShowSourceDiagnostics() {
        android.app.Activity act = getParentActivity();
        if (isFinishing() || act == null || act.isFinishing() || act.isDestroyed()
                || (visibleDialog != null && visibleDialog.isShowing())) return;
        final android.content.Context appCtx = act.getApplicationContext();
        AlertDialog.Builder details = new AlertDialog.Builder(act, getResourceProvider());
        details.setTitle(ColgramSubscriptionControls.label("Источники прокси", "Proxy Sources"));
        details.setMessage(org.colgram.core.ColgramProxyManager.getSourceDiagnostics());
        details.setNeutralButton(ColgramSubscriptionControls.label("Найти ещё прокси", "Find more proxies"), (d, w) -> {
            org.colgram.core.ColgramProxyManager.checkPoolNow();
            android.widget.Toast.makeText(appCtx,
                    ColgramSubscriptionControls.label("Ищем и проверяем рабочие прокси...", "Scanning for working proxies..."),
                    android.widget.Toast.LENGTH_SHORT).show();
        });
        details.setPositiveButton(ColgramSubscriptionControls.label("Закрыть", "Close"), null);
        showDialog(details.create());
    }""",
            """    private void colgramShowSourceDiagnostics() {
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
    }""",
        ],
        """    private void colgramShowSourceDiagnostics() {
        if (getParentActivity() == null) return;
        ColgramUiKit.showInfoSheet(
                getParentActivity(),
                getResourceProvider(),
                org.telegram.messenger.R.drawable.msg_online,
                ColgramSubscriptionControls.label("Источники прокси", "Proxy Sources"),
                org.colgram.core.ColgramProxyManager.getSourceDiagnostics()
                        + "\\n\\nТранспорт: " + colgramDiagnosticPill()
                        + " · " + org.colgram.core.ColgramDpiBypass.upstreamStatus(),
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

    private String colgramDiagnosticPill() {
        if (org.colgram.core.ColgramDpiBypass.isL3RelayCascadeActive()) {
            return "L3 · АКТИВ";
        }
        if (org.colgram.core.ColgramDpiBypass.isStrictL3WhitelistDetected()) {
            boolean l3Exhausted = org.colgram.core.ColgramDpiBypass.isL3SearchExhausted();
            return l3Exhausted ? "L3 · WARP/VPN" : "L3 · ПОИСК";
        }
        return org.colgram.core.ColgramDpiBypass.isBound() ? "ЛОКАЛЬНЫЙ" : "ОЖИДАНИЕ";
    }""",
        "ProxyListActivity.java migrate colgramShowSourceDiagnostics to ColgramUiKit.showInfoSheet",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """        if (!org.colgram.core.ColgramWarpTunnel.isBackendAvailable()) {
            android.widget.Toast.makeText(source, "WARP-бэкенд отсутствует в этой сборке", android.widget.Toast.LENGTH_LONG).show();
            return;
        }"""
        ],
        """        if (!org.colgram.core.ColgramWarpTunnel.isBackendAvailable()) {
            ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, "WARP-бэкенд отсутствует в этой сборке", true);
            return;
        }""",
        "ProxyListActivity.java migrate WARP unavailable toast to ColgramUiKit.showNotice",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """                if (getParentActivity() != null && context != null)
                    android.widget.Toast.makeText(context, "WARP: " + warpUiFailure, android.widget.Toast.LENGTH_LONG).show();"""
        ],
        """                if (getParentActivity() != null && context != null) {
                    ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, "WARP: " + warpUiFailure, true);
                }""",
        "ProxyListActivity.java migrate WARP error toast to ColgramUiKit.showNotice",
        superseded_marker="// COLGRAM_CG36_WARP_CONTROLS = 1",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """        } catch (Throwable failure) {
            colgramSystemDpiPending = false;
            android.widget.Toast.makeText(ctx, "Нет разрешения Android VPN", android.widget.Toast.LENGTH_SHORT).show();
            refreshWarpState();
        }"""
        ],
        """        } catch (Throwable failure) {
            colgramSystemDpiPending = false;
            ColgramUiKit.showNotice(this, org.telegram.messenger.R.drawable.msg_info, "Нет разрешения Android VPN", false);
            refreshWarpState();
        }""",
        "ProxyListActivity.java migrate VPN permission toast to ColgramUiKit.showNotice",
    )
    _pla_cg78_done = False
    if os.path.isfile(proxy_act):
        with open(proxy_act, "r", encoding="utf-8", errors="ignore") as _pla_f:
            _pla_cg78_done = "COLGRAM_CG78_USE_PROXY_SAVED = 1" in _pla_f.read()
    if not _pla_cg78_done:
        _patch_eol_variants(
            eol_patch_fn,
            proxy_act,
            [
                """            if (position == useProxyRow) {
                if (colgramRemoteProxyEnabled() || org.colgram.core.ColgramProxyManager.isProxySelectionPending()) {
                    org.colgram.core.ColgramProxyManager.onStockProxyToggle(false);
                    useProxySettings = false;
                } else {
                    colgramSubscription.stopForAlternativeRoute(getContext());
                    cancelWarpFromProxyScreen();
                    org.colgram.core.ColgramProxyManager.selectPublicProxy(getContext());
                }
                updateRows(true);
            } else if (position == rotationRow) {
                SharedConfig.proxyRotationEnabled = !SharedConfig.proxyRotationEnabled;
                TextCheckCell textCheckCell = (TextCheckCell) view;
                textCheckCell.setChecked(SharedConfig.proxyRotationEnabled);
                SharedConfig.saveConfig();

                updateRows(true);
            } else if (position >= proxyStartRow && position < proxyEndRow) {
                if (!selectedItems.isEmpty()) {
                    listAdapter.toggleSelected(position);
                    return;
                }
                SharedConfig.ProxyInfo info = proxyList.get(position - proxyStartRow);
                colgramSubscription.stopForAlternativeRoute(getContext());
                cancelWarpFromProxyScreen();"""
            ],
            """            if (position == useProxyRow) {
                boolean turnOff = colgramRemoteProxyEnabled() || org.colgram.core.ColgramProxyManager.isProxySelectionPending();
                useProxySettings = !turnOff;
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(!turnOff);
                }
                if (turnOff) {
                    org.colgram.core.ColgramProxyManager.onStockProxyToggle(false);
                } else {
                    colgramSubscription.stopForAlternativeRoute(getContext());
                    if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {
                        cancelWarpFromProxyScreen();
                    }
                    org.colgram.core.ColgramProxyManager.selectPublicProxy(getContext());
                }
                colgramSeedLastRouteState();
                updateRows(true);
            } else if (position == rotationRow) {
                SharedConfig.proxyRotationEnabled = !SharedConfig.proxyRotationEnabled;
                TextCheckCell textCheckCell = (TextCheckCell) view;
                textCheckCell.setChecked(SharedConfig.proxyRotationEnabled);
                SharedConfig.saveConfig();

                updateRows(true);
            } else if (position >= proxyStartRow && position < proxyEndRow) {
                if (!selectedItems.isEmpty()) {
                    listAdapter.toggleSelected(position);
                    return;
                }
                SharedConfig.ProxyInfo info = proxyList.get(position - proxyStartRow);
                colgramSubscription.stopForAlternativeRoute(getContext());
                if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {
                    cancelWarpFromProxyScreen();
                }""",
            "ProxyListActivity.java make useProxyRow toggle instant/animated and guard WARP teardown",
        )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """        if (rotationTimeoutInfoRow == -1) {
            useProxyShadowRow = rowCount++;
        } else {
            useProxyShadowRow = -1;
        }
        // Colgram: the WARP toggle belongs RIGHT under the proxy switch, above the server
        // list - below it it drowned under the published pool. The calls row that used to sit
        // here no longer exists upstream, so only the two WARP rows are allocated.
        callsRow = rowCount++;
        callsDetailRow = rowCount++;
        browserRow = rowCount++;
        browserDetailRow = rowCount++;
        warpRow = rowCount++;
        warpDetailRow = rowCount++;
        colgramSystemDpiRow = rowCount++;
        colgramDpiRow = rowCount++;
        colgramSubscriptionImportRow = rowCount++;
        colgramSubscriptionNodeRow = rowCount++;
        colgramSubscriptionToggleRow = rowCount++;
        colgramSubscriptionRemoveRow = rowCount++;
        connectionsHeaderRow = rowCount++;"""
        ],
        """        useProxyShadowRow = -1;
        // Colgram: the WARP toggle belongs RIGHT under the proxy switch, above the server
        // list - below it it drowned under the published pool. The calls row that used to sit
        // here no longer exists upstream, so only the two WARP rows are allocated.
        callsRow = rowCount++;
        callsDetailRow = rowCount++;
        browserRow = rowCount++;
        browserDetailRow = rowCount++;
        warpRow = rowCount++;
        warpDetailRow = rowCount++;
        colgramSystemDpiRow = rowCount++;
        colgramDpiRow = rowCount++;
        colgramSubscriptionImportRow = rowCount++;
        colgramSubscriptionNodeRow = rowCount++;
        colgramSubscriptionToggleRow = rowCount++;
        colgramSubscriptionRemoveRow = rowCount++;
        colgramSubscriptionShadowRow = rowCount++;
        connectionsHeaderRow = rowCount++;""",
        "ProxyListActivity.java remove double useProxyShadowRow gap and add colgramSubscriptionShadowRow",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """        colgramRouteHandler.removeCallbacks(colgramRouteRefresh);
        colgramRouteHandler.post(colgramRouteRefresh);"""
        ],
        """        colgramSeedLastRouteState();
        colgramRouteHandler.removeCallbacks(colgramRouteRefresh);
        colgramRouteHandler.postDelayed(colgramRouteRefresh, 1000L);""",
        "ProxyListActivity.java seed route state onResume before 1s refresh timer",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """        } else if (id == NotificationCenter.proxySettingsChanged) {
            updateRows(true);"""
        ],
        """        } else if (id == NotificationCenter.proxySettingsChanged) {
            useProxySettings = colgramRemoteProxyEnabled() || org.colgram.core.ColgramProxyManager.isProxySelectionPending();
            updateRows(true);""",
        "ProxyListActivity.java sync useProxySettings on proxySettingsChanged notification",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """                    } else if (position == colgramSubscriptionRemoveRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.msg_delete, ColgramMenuChrome.COLOR_ROSE);
                        ThemeBind.textColor(textCell.getTextView(), Theme.key_text_RedRegular);
                        textCell.setText(ColgramSubscriptionControls.label("Удалить подписку", "Remove subscription"), true);
                    } else if (position == callsRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.settings_calls, ColgramMenuChrome.COLOR_EMERALD);
                        textCell.setTextAndValue("Звонки", ColgramCallRoutes.summary(), true);
                    } else if (position == browserRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.msg_link, ColgramMenuChrome.COLOR_CYAN);
                        textCell.setTextAndValue("Браузер и ссылки", ColgramBrowserRoutes.summary(), true);
                    } else if (position == proxyAddRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.msg_add, ColgramMenuChrome.COLOR_BLUE);
                        textCell.setText(getString(R.string.AddProxy), deleteAllRow != -1);""",
            """                    } else if (position == colgramSubscriptionRemoveRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.msg_delete, ColgramMenuChrome.COLOR_ROSE);
                        textCell.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
                        textCell.setText(ColgramSubscriptionControls.label("Удалить подписку", "Remove subscription"), true);
                    } else if (position == callsRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.settings_calls, ColgramMenuChrome.COLOR_EMERALD);
                        textCell.setTextAndValue("Звонки", ColgramCallRoutes.summary(), true);
                    } else if (position == browserRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.msg_link, ColgramMenuChrome.COLOR_CYAN);
                        textCell.setTextAndValue("Браузер и ссылки", ColgramBrowserRoutes.summary(), true);
                    } else if (position == proxyAddRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.msg_add, ColgramMenuChrome.COLOR_BLUE);
                        textCell.setText(getString(R.string.AddProxy), deleteAllRow != -1);""",
        ],
        """                    } else if (position == colgramSubscriptionRemoveRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.msg_delete, ColgramMenuChrome.COLOR_ROSE);
                        ThemeBind.textColor(textCell.getTextView(), Theme.key_text_RedRegular);
                        textCell.setText(ColgramSubscriptionControls.label("Удалить подписку", "Remove subscription"), false);
                    } else if (position == callsRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.settings_calls, ColgramMenuChrome.COLOR_EMERALD);
                        textCell.setTextAndValue("Звонки", ColgramCallRoutes.summary(), false);
                    } else if (position == browserRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.msg_link, ColgramMenuChrome.COLOR_CYAN);
                        textCell.setTextAndValue("Браузер и ссылки", ColgramBrowserRoutes.summary(), false);
                    } else if (position == proxyAddRow) {
                        ColgramMenuChrome.applySettingIcon(textCell, R.drawable.msg_add, ColgramMenuChrome.COLOR_BLUE);
                        textCell.setText(getString(R.string.AddProxy), false);""",
        "ProxyListActivity.java remove stray bottom dividers on settings rows",
        superseded_marker='textCell.setText(getString(R.string.AddProxy), false);',
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """                    if (position == useProxyRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_BLUE, R.drawable.outline_shield_check);
                        checkCell.setTextAndValueAndCheck(getString(R.string.UseProxySettings),
                                org.colgram.core.ColgramProxyManager.getProxySelectionStatus(),
                                useProxySettings || org.colgram.core.ColgramProxyManager.isProxySelectionPending(), true, false);
                    } else if (position == warpRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.msg_speed);
                        checkCell.setTextAndValueAndCheck("Использовать Cloudflare WARP", warpStatusForProxyScreen(),
                                org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending, true, false);
                    } else if (position == colgramSystemDpiRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.outline_shield_check);
                        boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())
                                || "starting".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));
                        checkCell.setTextAndValueAndCheck("Обход для всех приложений", colgramSystemDpiStatus(),
                                sysActive, true, true);"""
        ],
        """                    if (position == useProxyRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_BLUE, R.drawable.outline_shield_check, false);
                        checkCell.setTextAndValueAndCheck(getString(R.string.UseProxySettings),
                                colgramUseProxySubtitle(),
                                useProxySettings || org.colgram.core.ColgramProxyManager.isProxySelectionPending(), true, false);
                    } else if (position == warpRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.msg_speed);
                        checkCell.setTextAndValueAndCheck("Использовать Cloudflare WARP", warpStatusForProxyScreen(),
                                org.colgram.core.ColgramConfig.isWarpEnabled() || warpStartPending, true, false);
                    } else if (position == colgramSystemDpiRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.outline_shield_check);
                        boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())
                                || "starting".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));
                        checkCell.setTextAndValueAndCheck("Обход для всех приложений", colgramSystemDpiStatus(),
                                sysActive, true, false);""",
        "ProxyListActivity.java align useProxyRow subtitle/icon and remove colgramSystemDpiRow bottom divider",
        superseded_marker="// COLGRAM_CG34_SYSVPN_BIND = 1",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """                    cell.setItemSelected(selectedItems.contains(proxyList.get(position - proxyStartRow)), false);
                    cell.setSelectionEnabled(!selectedItems.isEmpty(), false);
                    break;"""
        ],
        """                    cell.setItemSelected(selectedItems.contains(proxyList.get(position - proxyStartRow)), false);
                    cell.setSelectionEnabled(!selectedItems.isEmpty(), false);
                    cell.updateStatus();
                    break;""",
        "ProxyListActivity.java refresh TextDetailProxyCell status on bind",
    )
    _has_telemetry = False
    if os.path.exists(proxy_act):
        with open(proxy_act, "r", encoding="utf-8", errors="ignore") as _pf:
            _has_telemetry = "VIEW_TYPE_COLGRAM_TELEMETRY" in _pf.read()
    if _has_telemetry:
        _patch_eol_variants(
            eol_patch_fn,
            proxy_act,
            [
                """                case VIEW_TYPE_COLGRAM_HERO:
                    view = new ColgramMenuChrome.HeroBannerCell(mContext);
                    break;
                case VIEW_TYPE_COLGRAM_TELEMETRY:
                    view = new ColgramUiKit.LiveTelemetryCardView(mContext);
                    break;"""
            ],
            """                case VIEW_TYPE_COLGRAM_HERO:
                    view = new ColgramMenuChrome.HeroBannerCell(mContext);
                    view.setTag(RecyclerListView.TAG_NOT_SECTION);
                    break;
                case VIEW_TYPE_COLGRAM_TELEMETRY:
                    view = new ColgramUiKit.LiveTelemetryCardView(mContext);
                    view.setTag(RecyclerListView.TAG_NOT_SECTION);
                    break;""",
            "ProxyListActivity.java mark Hero and Telemetry cards TAG_NOT_SECTION",
        )
    else:
        _patch_eol_variants(
            eol_patch_fn,
            proxy_act,
            [
                """                case VIEW_TYPE_COLGRAM_HERO:
                    view = new ColgramMenuChrome.HeroBannerCell(mContext);
                    break;
                case VIEW_TYPE_SHADOW:"""
            ],
            """                case VIEW_TYPE_COLGRAM_HERO:
                    view = new ColgramMenuChrome.HeroBannerCell(mContext);
                    view.setTag(RecyclerListView.TAG_NOT_SECTION);
                    break;
                case VIEW_TYPE_SHADOW:""",
            "ProxyListActivity.java mark Hero card TAG_NOT_SECTION (pre-telemetry)",
        )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """                case VIEW_TYPE_TEXT_SETTING:
                    view = new TextSettingsCell(mContext);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_HEADER:
                    view = new HeaderCell(mContext);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_TEXT_CHECK:
                    view = new TextCheckCell(mContext);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_INFO:
                    view = new TextInfoPrivacyCell(mContext);
                    break;
                case VIEW_TYPE_SLIDE_CHOOSER:
                    view = new SlideChooseView(mContext);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;
                case VIEW_TYPE_PROXY_DETAIL:
                default:
                    view = new TextDetailProxyCell(mContext);
                    ThemeBind.backgroundColor(view, Theme.key_windowBackgroundWhite);
                    break;""",
            """                case VIEW_TYPE_TEXT_SETTING:
                    view = new TextSettingsCell(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;
                case VIEW_TYPE_HEADER:
                    view = new HeaderCell(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;
                case VIEW_TYPE_TEXT_CHECK:
                    view = new TextCheckCell(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;
                case VIEW_TYPE_INFO:
                    view = new TextInfoPrivacyCell(mContext);
                    break;
                case VIEW_TYPE_SLIDE_CHOOSER:
                    view = new SlideChooseView(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;
                case VIEW_TYPE_PROXY_DETAIL:
                default:
                    view = new TextDetailProxyCell(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;""",
        ],
        """                case VIEW_TYPE_TEXT_SETTING:
                    view = new TextSettingsCell(mContext);
                    break;
                case VIEW_TYPE_HEADER:
                    view = new HeaderCell(mContext);
                    break;
                case VIEW_TYPE_TEXT_CHECK:
                    view = new TextCheckCell(mContext);
                    break;
                case VIEW_TYPE_INFO:
                    view = new TextInfoPrivacyCell(mContext);
                    break;
                case VIEW_TYPE_SLIDE_CHOOSER:
                    view = new SlideChooseView(mContext);
                    break;
                case VIEW_TYPE_PROXY_DETAIL:
                default:
                    view = new TextDetailProxyCell(mContext);
                    break;""",
        "ProxyListActivity.java let section theme paint card backgrounds cleanly",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """            } else if (position == colgramSubscriptionRemoveRow) {
                return -21;"""
        ],
        """            } else if (position == colgramSubscriptionRemoveRow) {
                return -21;
            } else if (position == colgramSubscriptionShadowRow) {
                return -27;""",
        "ProxyListActivity.java assign unique id -27 to colgramSubscriptionShadowRow",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """            } else if (position == useProxyShadowRow || position == proxyShadowRow) {
                return VIEW_TYPE_SHADOW;"""
        ],
        """            } else if (position == useProxyShadowRow || position == proxyShadowRow || position == colgramSubscriptionShadowRow) {
                return VIEW_TYPE_SHADOW;""",
        "ProxyListActivity.java route colgramSubscriptionShadowRow to VIEW_TYPE_SHADOW",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """        ArrayList<ThemeDescription> themeDescriptions = new ArrayList<>();

        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_CELLBACKGROUNDCOLOR, new Class[]{TextSettingsCell.class, TextCheckCell.class, HeaderCell.class, TextDetailProxyCell.class}, null, null, null, Theme.key_windowBackgroundWhite));
        themeDescriptions.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_windowBackgroundGray));""",
            """        ArrayList<ThemeDescription> themeDescriptions = new ArrayList<>();


//        themeDescriptions.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_actionBarDefault));""",
        ],
        """        ArrayList<ThemeDescription> themeDescriptions = new ArrayList<>();
        // SimpleActionBar manages its own glass header; do NOT paint opaque actionBar background.""",
        "ProxyListActivity.java remove legacy FLAG_CELLBACKGROUNDCOLOR override",
        superseded_marker="SimpleActionBar manages its own glass header",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """        themeDescriptions.add(new ThemeDescription(listView, 0,
                new Class[]{ColgramMenuChrome.HeroBannerCell.class}, null, null, () -> {
            if (listView != null) {
                for (int i = 0; i < listView.getChildCount(); i++) {
                    View ch = listView.getChildAt(i);
                    if (ch instanceof ColgramMenuChrome.HeroBannerCell) {
                        ((ColgramMenuChrome.HeroBannerCell) ch).updateTheme();
                    }
                }
            }
        }, Theme.key_windowBackgroundWhite));"""
        ],
        """        themeDescriptions.add(new ThemeDescription(listView, 0,
                new Class[]{ColgramMenuChrome.HeroBannerCell.class, ColgramUiKit.LiveTelemetryCardView.class}, null, null, () -> {
            if (listView != null) {
                for (int i = 0; i < listView.getChildCount(); i++) {
                    View ch = listView.getChildAt(i);
                    if (ch instanceof ColgramMenuChrome.HeroBannerCell) {
                        ((ColgramMenuChrome.HeroBannerCell) ch).updateTheme();
                    } else if (ch instanceof ColgramUiKit.LiveTelemetryCardView) {
                        ((ColgramUiKit.LiveTelemetryCardView) ch).bindTheme();
                    }
                }
            }
        }, Theme.key_windowBackgroundWhite));""",
        "ProxyListActivity.java bindTheme() on LiveTelemetryCardView during theme changes",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """            colgramLastProxyPending = proxyPending;
            colgramLastWarpDesired = warpDesired;
            colgramRouteHandler.postDelayed(this, 1000L);"""
        ],
        """            colgramLastProxyPending = proxyPending;
            colgramLastWarpDesired = warpDesired;
            boolean colgramIdleRoute = !proxyPending && !colgramSystemDpiPending && !warpStartPending;
            colgramRouteHandler.postDelayed(this, colgramIdleRoute ? 2000L : 1000L);""",
        "ProxyListActivity.java slow colgramRouteRefresh polling when route state is idle",
        superseded_marker=("// colgram-cg644-route-poll-5s", "colgramIdleRoute ? 5000L : 2000L"),
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """                } else if (currentInfo.available) {
                    if (currentInfo.ping != 0) {
                        valueTextView.setText(getString(R.string.Available) + ", " + LocaleController.formatString("Ping", R.string.Ping, currentInfo.ping));
                    } else {
                        valueTextView.setText(getString(R.string.Available));
                    }
                    colorKey = Theme.key_windowBackgroundWhiteGreenText;"""
        ],
        """                } else if (currentInfo.available) {
                    boolean viaBypass = org.colgram.core.ColgramProxyManager.isViaLocalBypass(currentInfo);
                    String availLabel = viaBypass
                            ? ColgramSubscriptionControls.label("Доступен (через обход)", "Available (via bypass)")
                            : getString(R.string.Available);
                    if (currentInfo.ping != 0) {
                        valueTextView.setText(availLabel + ", " + LocaleController.formatString("Ping", R.string.Ping, currentInfo.ping));
                    } else {
                        valueTextView.setText(availLabel);
                    }
                    colorKey = Theme.key_windowBackgroundWhiteGreenText;""",
        "ProxyListActivity.java label proxies available via local DPI bypass",
    )
    _pa_txt_probe = ""
    if os.path.exists(proxy_act):
        with open(proxy_act, "r", encoding="utf-8", errors="ignore") as _pf:
            _pa_txt_probe = _pf.read()
    if "COLGRAM_CG41_TRACK_PROBE_FRONTS" not in _pa_txt_probe:
        _patch_eol_variants(
            eol_patch_fn,
            proxy_act,
            [
                """            final Runnable timeout = () -> {
                if (!completed.compareAndSet(false, true)) {
                    return;
                }
                finishProxyCheck(proxyInfo, -1);
            };
            AndroidUtilities.runOnUIThread(timeout, STOCK_PROXY_CHECK_TIMEOUT_MS);
            ConnectionsManager.getInstance(currentAccount).checkProxy(proxyInfo.settings, time -> AndroidUtilities.runOnUIThread(() -> {
                if (!completed.compareAndSet(false, true)) {
                    return;
                }
                AndroidUtilities.cancelRunOnUIThread(timeout);
                finishProxyCheck(proxyInfo, time);
            }));
        }
    }"""
        ],
        """            final Runnable timeout = () -> {
                if (!completed.compareAndSet(false, true)) {
                    return;
                }
                colgramFinishOrRetryProxyCheck(proxyInfo, -1);
            };
            AndroidUtilities.runOnUIThread(timeout, STOCK_PROXY_CHECK_TIMEOUT_MS);
            ConnectionsManager.getInstance(currentAccount).checkProxy(proxyInfo.settings, time -> AndroidUtilities.runOnUIThread(() -> {
                if (!completed.compareAndSet(false, true)) {
                    return;
                }
                AndroidUtilities.cancelRunOnUIThread(timeout);
                colgramFinishOrRetryProxyCheck(proxyInfo, time);
            }));
        }
    }

    private void colgramFinishOrRetryProxyCheck(final SharedConfig.ProxyInfo proxyInfo, long time) {
        if (time >= 0 || isFinishing() || proxyInfo == null || proxyInfo.settings == null
                || proxyInfo.settings.getType() == ProxySettings.Type.WEB
                || !org.colgram.core.ColgramProxyManager.canUseLocalBypassForProxy(getContext(), proxyInfo.settings.getAddress())) {
            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);
            finishProxyCheck(proxyInfo, time);
            return;
        }
        final org.colgram.core.ColgramLocalTcpFront front;
        try {
            front = new org.colgram.core.ColgramLocalTcpFront(
                    proxyInfo.settings.getAddress(), proxyInfo.settings.getPort(), true);
        } catch (Throwable unavailable) {
            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);
            finishProxyCheck(proxyInfo, -1);
            return;
        }
        Object built = org.colgram.core.ColgramProxyManager.buildLocalFrontProxySettings(proxyInfo, front.port());
        if (!(built instanceof ProxySettings)) {
            front.close();
            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);
            finishProxyCheck(proxyInfo, -1);
            return;
        }
        final AtomicBoolean bypassDone = new AtomicBoolean(false);
        final Runnable bypassTimeout = () -> {
            if (!bypassDone.compareAndSet(false, true)) {
                return;
            }
            front.close();
            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, false);
            finishProxyCheck(proxyInfo, -1);
        };
        AndroidUtilities.runOnUIThread(bypassTimeout, STOCK_PROXY_CHECK_TIMEOUT_MS);
        ConnectionsManager.getInstance(currentAccount).checkProxy((ProxySettings) built, bypassTime -> AndroidUtilities.runOnUIThread(() -> {
            if (!bypassDone.compareAndSet(false, true)) {
                return;
            }
            AndroidUtilities.cancelRunOnUIThread(bypassTimeout);
            front.close();
            org.colgram.core.ColgramProxyManager.markViaLocalBypass(proxyInfo, bypassTime >= 0);
            finishProxyCheck(proxyInfo, bypassTime);
        }));
    }""",
        "ProxyListActivity.java retry failed proxy checks via ColgramDpiBypass/ColgramLocalTcpFront",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """                builder.setPositiveButton(getString(R.string.Delete), (dialog, which) -> {
                    for (SharedConfig.ProxyInfo info : proxyList) {
                        SharedConfig.deleteProxy(info);
                    }
                    useProxySettings = false;
                    NotificationCenter.getGlobalInstance().removeObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
                    NotificationCenter.getGlobalInstance().addWeakObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                    updateRows(true);
                    if (listAdapter != null) {
                        listAdapter.notifyItemChanged(useProxyRow, ListAdapter.PAYLOAD_CHECKED_CHANGED);
                        listAdapter.clearSelected();
                    }
                });""",
            """                builder.setPositiveButton(getString(R.string.Delete), (dialog, which) -> {
                    for (SharedConfig.ProxyInfo info : proxyList) {
                        SharedConfig.deleteProxy(info);
                    }
                    useProxySettings = false;
                    NotificationCenter.getGlobalInstance().removeObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
                    NotificationCenter.getGlobalInstance().addObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                    updateRows(true);
                    if (listAdapter != null) {
                        listAdapter.notifyItemChanged(useProxyRow, ListAdapter.PAYLOAD_CHECKED_CHANGED);
                        listAdapter.clearSelected();
                    }
                });""",
        ],
        """                builder.setPositiveButton(getString(R.string.Delete), (dialog, which) -> {
                    for (SharedConfig.ProxyInfo info : proxyList) {
                        SharedConfig.deleteProxy(info);
                    }
                    useProxySettings = false;
                    org.colgram.core.ColgramProxyManager.onTelegramProxyCleared();
                    NotificationCenter.getGlobalInstance().removeObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
                    NotificationCenter.getGlobalInstance().addWeakObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                    updateRows(true);
                    if (listAdapter != null) {
                        listAdapter.notifyItemChanged(useProxyRow, ListAdapter.PAYLOAD_CHECKED_CHANGED);
                        listAdapter.clearSelected();
                    }
                });""",
        "ProxyListActivity.java sync ColgramProxyManager when deleting all proxies",
        superseded_marker="org.colgram.core.ColgramProxyManager.onTelegramProxyCleared();\n                    NotificationCenter.getGlobalInstance().removeObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """                    case MENU_DELETE:
                        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
                        builder.setMessage(getString(selectedItems.size() > 1 ? R.string.DeleteProxyMultiConfirm : R.string.DeleteProxyConfirm));
                        builder.setNegativeButton(getString(R.string.Cancel), null);
                        builder.setTitle(getString(R.string.DeleteProxyTitle));
                        builder.setPositiveButton(getString(R.string.Delete), (dialog, which) -> {
                            for (SharedConfig.ProxyInfo info : selectedItems) {
                                SharedConfig.deleteProxy(info);
                            }
                            if (SharedConfig.currentProxy == null) {
                                useProxySettings = false;
                            }
                            NotificationCenter.getGlobalInstance().removeObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
                            NotificationCenter.getGlobalInstance().addWeakObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                            updateRows(true);
                            if (listAdapter != null) {
                                if (SharedConfig.currentProxy == null) {
                                    listAdapter.notifyItemChanged(useProxyRow, ListAdapter.PAYLOAD_CHECKED_CHANGED);
                                }
                                listAdapter.clearSelected();
                            }
                        });
                        AlertDialog dialog = builder.create();
                        showDialog(dialog);
                        TextView button = (TextView) dialog.getButton(DialogInterface.BUTTON_POSITIVE);
                        if (button != null) {
                            ThemeBind.textColor(button, Theme.key_text_RedBold);
                        }
                        break;
                    case MENU_SHARE:
                        StringBuilder links = new StringBuilder();
                        for (SharedConfig.ProxyInfo info : selectedItems) {
                            if (links.length() > 0) {
                                links.append("\\n\\n");
                            }
                            links.append(info.settings.getLink());
                        }

                        Intent shareIntent = new Intent(Intent.ACTION_SEND);
                        shareIntent.setType("text/plain");
                        shareIntent.putExtra(Intent.EXTRA_TEXT, links.toString());
                        Intent chooserIntent = Intent.createChooser(shareIntent, getString(selectedItems.size() > 1 ? R.string.ShareLinks : R.string.ShareLink));
                        chooserIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        context.startActivity(chooserIntent);

                        if (listAdapter != null) {
                            listAdapter.clearSelected();
                        }
                        break;""",
            """                    case MENU_DELETE:
                        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
                        builder.setMessage(getString(selectedItems.size() > 1 ? R.string.DeleteProxyMultiConfirm : R.string.DeleteProxyConfirm));
                        builder.setNegativeButton(getString(R.string.Cancel), null);
                        builder.setTitle(getString(R.string.DeleteProxyTitle));
                        builder.setPositiveButton(getString(R.string.Delete), (dialog, which) -> {
                            for (SharedConfig.ProxyInfo info : selectedItems) {
                                SharedConfig.deleteProxy(info);
                            }
                            if (SharedConfig.currentProxy == null) {
                                useProxySettings = false;
                            }
                            NotificationCenter.getGlobalInstance().removeObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
                            NotificationCenter.getGlobalInstance().addObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                            updateRows(true);
                            if (listAdapter != null) {
                                if (SharedConfig.currentProxy == null) {
                                    listAdapter.notifyItemChanged(useProxyRow, ListAdapter.PAYLOAD_CHECKED_CHANGED);
                                }
                                listAdapter.clearSelected();
                            }
                        });
                        AlertDialog dialog = builder.create();
                        showDialog(dialog);
                        TextView button = (TextView) dialog.getButton(DialogInterface.BUTTON_POSITIVE);
                        if (button != null) {
                            button.setTextColor(Theme.getColor(Theme.key_text_RedBold));
                        }
                        break;
                    case MENU_SHARE:
                        StringBuilder links = new StringBuilder();
                        for (SharedConfig.ProxyInfo info : selectedItems) {
                            if (links.length() > 0) {
                                links.append("\\n\\n");
                            }
                            links.append(info.settings.getLink());
                        }

                        Intent shareIntent = new Intent(Intent.ACTION_SEND);
                        shareIntent.setType("text/plain");
                        shareIntent.putExtra(Intent.EXTRA_TEXT, links.toString());
                        Intent chooserIntent = Intent.createChooser(shareIntent, getString(selectedItems.size() > 1 ? R.string.ShareLinks : R.string.ShareLink));
                        chooserIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        context.startActivity(chooserIntent);

                        if (listAdapter != null) {
                            listAdapter.clearSelected();
                        }
                        break;""",
        ],
        """                    case MENU_DELETE:
                        android.app.Activity deleteAct = getParentActivity();
                        if (isFinishing() || deleteAct == null || deleteAct.isFinishing() || deleteAct.isDestroyed() || visibleDialog != null) {
                            break;
                        }
                        AlertDialog.Builder builder = new AlertDialog.Builder(deleteAct, getResourceProvider());
                        builder.setMessage(getString(selectedItems.size() > 1 ? R.string.DeleteProxyMultiConfirm : R.string.DeleteProxyConfirm));
                        builder.setNegativeButton(getString(R.string.Cancel), null);
                        builder.setTitle(getString(R.string.DeleteProxyTitle));
                        builder.setPositiveButton(getString(R.string.Delete), (dialog, which) -> {
                            boolean deletedCurrent = SharedConfig.currentProxy != null && selectedItems.contains(SharedConfig.currentProxy);
                            for (SharedConfig.ProxyInfo info : selectedItems) {
                                SharedConfig.deleteProxy(info);
                            }
                            if (SharedConfig.currentProxy == null || deletedCurrent) {
                                useProxySettings = false;
                                org.colgram.core.ColgramProxyManager.onTelegramProxyCleared();
                            }
                            NotificationCenter.getGlobalInstance().removeObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
                            NotificationCenter.getGlobalInstance().addWeakObserver(ProxyListActivity.this, NotificationCenter.proxySettingsChanged);
                            updateRows(true);
                            if (listAdapter != null) {
                                if (SharedConfig.currentProxy == null) {
                                    listAdapter.notifyItemChanged(useProxyRow, ListAdapter.PAYLOAD_CHECKED_CHANGED);
                                }
                                listAdapter.clearSelected();
                            }
                        });
                        AlertDialog dialog = builder.create();
                        showDialog(dialog);
                        TextView button = (TextView) dialog.getButton(DialogInterface.BUTTON_POSITIVE);
                        if (button != null) {
                            ThemeBind.textColor(button, Theme.key_text_RedBold);
                        }
                        break;
                    case MENU_SHARE:
                        StringBuilder links = new StringBuilder();
                        for (SharedConfig.ProxyInfo info : selectedItems) {
                            if (links.length() > 0) {
                                links.append("\\n\\n");
                            }
                            links.append(info.settings.getLink());
                        }

                        Intent shareIntent = new Intent(Intent.ACTION_SEND);
                        shareIntent.setType("text/plain");
                        shareIntent.putExtra(Intent.EXTRA_TEXT, links.toString());
                        Intent chooserIntent = Intent.createChooser(shareIntent, getString(selectedItems.size() > 1 ? R.string.ShareLinks : R.string.ShareLink));
                        chooserIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        android.app.Activity shareAct = getParentActivity();
                        android.content.Context shareCtx = shareAct != null ? shareAct : context;
                        try {
                            if (shareCtx != null) {
                                shareCtx.startActivity(chooserIntent);
                            }
                        } catch (android.content.ActivityNotFoundException ignored) {}

                        if (listAdapter != null) {
                            listAdapter.clearSelected();
                        }
                        break;""",
        "ProxyListActivity.java harden MENU_DELETE and MENU_SHARE guards and sync manager",
        superseded_marker="boolean deletedCurrent = SharedConfig.currentProxy != null && selectedItems.contains(SharedConfig.currentProxy);",
    )
    _patch_eol_variants(
        eol_patch_fn,
        proxy_act,
        [
            """        public void clearSelected() {
            selectedItems.clear();
            notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_CHANGED);
            checkActionMode();
        }

        private void checkActionMode() {
            int selectedCount = selectedItems.size();
            boolean actionModeShowed = simpleActionBar.isActionModeShowed();
            if (selectedCount > 0) {
                simpleActionBar.setActionModeCount(selectedCount, actionModeShowed);
                if (!actionModeShowed) {
                    simpleActionBar.showActionMode();
                    notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_MODE_CHANGED);
                }
            } else if (actionModeShowed) {
                simpleActionBar.hideActionMode();
                notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_MODE_CHANGED);
            }
        }""",
            """        public void clearSelected() {
            selectedItems.clear();
            notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_CHANGED);
            checkActionMode();
        }

        private void checkActionMode() {
            int selectedCount = selectedItems.size();
            boolean actionModeShowed = actionBar.isActionModeShowed();
            if (selectedCount > 0) {
                selectedCountTextView.setNumber(selectedCount, actionModeShowed);
                if (!actionModeShowed) {
                    actionBar.showActionMode();
                    notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_MODE_CHANGED);
                }
            } else if (actionModeShowed) {
                actionBar.hideActionMode();
                notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_MODE_CHANGED);
            }
        }""",
        ],
        """        public void clearSelected() {
            selectedItems.clear();
            if (proxyStartRow >= 0 && proxyEndRow > proxyStartRow) {
                notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_CHANGED);
            }
            checkActionMode();
        }

        private void checkActionMode() {
            int selectedCount = selectedItems.size();
            boolean actionModeShowed = simpleActionBar.isActionModeShowed();
            if (selectedCount > 0) {
                simpleActionBar.setActionModeCount(selectedCount, actionModeShowed);
                if (!actionModeShowed) {
                    simpleActionBar.showActionMode();
                    if (proxyStartRow >= 0 && proxyEndRow > proxyStartRow) {
                        notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_MODE_CHANGED);
                    }
                }
            } else if (actionModeShowed) {
                simpleActionBar.hideActionMode();
                if (proxyStartRow >= 0 && proxyEndRow > proxyStartRow) {
                    notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_MODE_CHANGED);
                }
            }
        }""",
        "ProxyListActivity.java guard clearSelected and checkActionMode against unset proxyStartRow",
        superseded_marker="if (proxyStartRow >= 0 && proxyEndRow > proxyStartRow) {\n                notifyItemRangeChanged(proxyStartRow, proxyEndRow - proxyStartRow, PAYLOAD_SELECTION_CHANGED);",
    )
    if os.path.isfile(proxy_act) and "protected boolean useSimpleActionBar()" not in open(proxy_act, "r", encoding="utf-8", errors="ignore").read():
        _patch_eol_variants(
            eol_patch_fn,
            proxy_act,
            [
                """        themeDescriptions.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_windowBackgroundGray));"""
            ],
            """        themeDescriptions.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_windowBackgroundGray));
        themeDescriptions.add(new ThemeDescription(actionBar, 0, null, null, null, () -> ColgramMenuChrome.styleActionBar(actionBar), Theme.key_actionBarDefault));""",
            "ProxyListActivity.java restyle actionBar via ThemeDescriptionDelegate on theme switch",
        )
    # Two-tier setAppPaused + CG44 ColgramOptimizer smart background network gate:
    # - Screen-ON while appResumeCount==0 skips native_resumeNetwork(false) + ping stampede
    #   unless ColgramOptimizer.shouldKeepBackgroundNetwork(ctx, hasBots, broadcastActive).
    # - Background/idle/warm/screen-off pauses cleanly when shouldKeepBackgroundNetwork is false.
    _cm_has_push_dedup = False
    if os.path.isfile(conn_mgr):
        with open(conn_mgr, "r", encoding="utf-8", errors="ignore") as _cmf:
            _cm_has_push_dedup = "colgramEnsurePushConnectionEnabled(" in _cmf.read()
    _push_enable_stmt = (
        "colgramEnsurePushConnectionEnabled(true);"
        if _cm_has_push_dedup
        else "native_setPushConnectionEnabled(currentAccount, true);"
    )
    _set_app_paused_body_raw = f"""        if (appResumeCount == 0 && !value && byScreenState) {{
            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;
            boolean colgramBroadcastWake = org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();
            boolean colgramWakeHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)
                    || (colgramWakeCtx != null && org.colgram.core.ColgramBotSync.getBotToken(colgramWakeCtx, currentAccount) != null);
            boolean colgramAlwaysBgWake = org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(
                    colgramWakeCtx, colgramWakeHasBots, colgramBroadcastWake);
            if (colgramAlwaysBgWake) {{
                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {{
                    try {{
                        {_push_enable_stmt}
                    }} catch (Throwable ignored) {{}}
                }}
                native_resumeNetwork(currentAccount, false);
                checkConnection();
            }} else if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {{
                try {{
                    {_push_enable_stmt}
                }} catch (Throwable ignored) {{}}
            }}
            return;
        }}
        if (appResumeCount == 0) {{
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {{
                try {{
                    {_push_enable_stmt}
                }} catch (Throwable ignored) {{}}
            }}
            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;
            boolean colgramBroadcastActive = org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();
            boolean colgramHasBots = (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot)
                    || (colgramPauseCtx != null && org.colgram.core.ColgramBotSync.getBotToken(colgramPauseCtx, currentAccount) != null);
            // colgram-cg46-screenon-alwaysbg-keepalive
            boolean colgramScreenOnAlwaysBg = ApplicationLoader.isScreenOn
                    && org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()
                    && !org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramPauseCtx);
            boolean colgramKeepGenericAlive = colgramScreenOnAlwaysBg
                    || (org.colgram.core.ColgramOptimizer.shouldKeepBackgroundNetwork(
                            colgramPauseCtx, colgramHasBots, colgramBroadcastActive)
                        && (colgramBroadcastActive || (!byScreenState && ApplicationLoader.isScreenOn)));
            if (!colgramKeepGenericAlive) {{
                if (lastPauseTime == 0) {{
                    lastPauseTime = System.currentTimeMillis();
                }}
                native_pauseNetwork(currentAccount);
            }}
        }} else {{
            if (appPaused) {{
                return;
            }}
            if (BuildVars.LOGS_ENABLED) {{
                FileLog.d("reset app pause time");
            }}
            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {{
                getContactsController().checkContacts();
            }}
            lastPauseTime = 0;
            native_resumeNetwork(currentAccount, false);
            checkConnection();
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {{
                try {{
                    {_push_enable_stmt}
                }} catch (Throwable ignored) {{}}
            }}
        }}"""
    if _cm_has_push_dedup:
        _set_app_paused_body = (
            "        // colgram-cg42-setapppaused-safe-push\n"
            "        // colgram-cg43-setapppaused-broadcast-safe-push\n"
            "        // colgram-cg44-smart-bg-pause\n"
            + _set_app_paused_body_raw
        )
    else:
        _set_app_paused_body = (
            "        // colgram-cg44-raw-bg-pause\n"
            + _set_app_paused_body_raw
        )
    _safe_patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """        // colgram-cg42-setapppaused-safe-push
        // colgram-cg43-setapppaused-broadcast-safe-push
        if (appResumeCount == 0 && !value && byScreenState) {
            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;
            boolean colgramAlwaysBgWake = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();
            boolean colgramThrottleWake = colgramWakeCtx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramWakeCtx);
            if (colgramAlwaysBgWake && !colgramThrottleWake) {
                try {
                    colgramEnsurePushConnectionEnabled(true);
                } catch (Throwable ignored) {}
                native_resumeNetwork(currentAccount, false);
                checkConnection();
                return;
            }
        }
        if (appResumeCount == 0) {
            if (!value && byScreenState) {
                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {
                    try {
                        colgramEnsurePushConnectionEnabled(true);
                    } catch (Throwable ignored) {}
                }
                resumeNetworkMaybe();
                checkConnection();
                return;
            }
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {
                try {
                    colgramEnsurePushConnectionEnabled(true);
                } catch (Throwable ignored) {}
            }
            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;
            // colgram-cg43-broadcast-keepalive
            boolean colgramKeepGenericAlive = (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()
                    && !byScreenState
                    && ApplicationLoader.isScreenOn
                    && (colgramPauseCtx == null || !org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramPauseCtx)))
                    || org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();
            if (!colgramKeepGenericAlive) {
                if (lastPauseTime == 0) {
                    lastPauseTime = System.currentTimeMillis();
                }
                native_pauseNetwork(currentAccount);
            }
        } else {
            if (appPaused) {
                return;
            }
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("reset app pause time");
            }
            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {
                getContactsController().checkContacts();
            }
            lastPauseTime = 0;
            native_resumeNetwork(currentAccount, false);
            checkConnection();
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {
                try {
                    colgramEnsurePushConnectionEnabled(true);
                } catch (Throwable ignored) {}
            }
        }""",
            """        if (appResumeCount == 0 && !value && byScreenState) {
            android.content.Context colgramWakeCtx = ApplicationLoader.applicationContext;
            boolean colgramAlwaysBgWake = org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();
            boolean colgramThrottleWake = colgramWakeCtx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramWakeCtx);
            if (colgramAlwaysBgWake && !colgramThrottleWake) {
                try {
                    native_setPushConnectionEnabled(currentAccount, true);
                } catch (Throwable ignored) {}
                native_resumeNetwork(currentAccount, false);
                checkConnection();
                return;
            }
        }
        if (appResumeCount == 0) {
            if (!value && byScreenState) {
                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {
                    try {
                        native_setPushConnectionEnabled(currentAccount, true);
                    } catch (Throwable ignored) {}
                }
                resumeNetworkMaybe();
                checkConnection();
                return;
            }
            if (lastPauseTime == 0) {
                lastPauseTime = System.currentTimeMillis();
            }
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {
                try {
                    native_setPushConnectionEnabled(currentAccount, true);
                } catch (Throwable ignored) {}
            }
            android.content.Context colgramPauseCtx = ApplicationLoader.applicationContext;
            // colgram-cg43-broadcast-keepalive
            boolean colgramKeepGenericAlive = (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()
                    && !byScreenState
                    && ApplicationLoader.isScreenOn
                    && (colgramPauseCtx == null || !org.colgram.core.ColgramPowerGuard.shouldThrottle(colgramPauseCtx)))
                    || org.colgram.core.ColgramColemailerEngine.isBackgroundBroadcastActive();
            if (!colgramKeepGenericAlive) {
                native_pauseNetwork(currentAccount);
            }
        } else {
            if (appPaused) {
                return;
            }
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("reset app pause time");
            }
            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {
                getContactsController().checkContacts();
            }
            lastPauseTime = 0;
            native_resumeNetwork(currentAccount, false);
            checkConnection();
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {
                try {
                    native_setPushConnectionEnabled(currentAccount, true);
                } catch (Throwable ignored) {}
            }
        }""",
            """        if (appResumeCount == 0) {
            if (!value && byScreenState) {
                if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {
                    try {
                        native_setPushConnectionEnabled(currentAccount, true);
                    } catch (Throwable ignored) {}
                }
                resumeNetworkMaybe();
                checkConnection();
                return;
            }
            if (lastPauseTime == 0) {
                lastPauseTime = System.currentTimeMillis();
            }
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {
                try {
                    native_setPushConnectionEnabled(currentAccount, true);
                } catch (Throwable ignored) {}
            }
            native_pauseNetwork(currentAccount);
        } else {
            if (appPaused) {
                return;
            }
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("reset app pause time");
            }
            if (lastPauseTime != 0 && System.currentTimeMillis() - lastPauseTime > 5000) {
                getContactsController().checkContacts();
            }
            lastPauseTime = 0;
            native_resumeNetwork(currentAccount, false);
            checkConnection();
            if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled() || isPushConnectionEnabled()) {
                try {
                    native_setPushConnectionEnabled(currentAccount, true);
                } catch (Throwable ignored) {}
            }
        }""",
        ],
        _set_app_paused_body,
        "ConnectionsManager.java CG44 gate screen-ON wake and background pause via ColgramOptimizer.shouldKeepBackgroundNetwork",
        superseded_marker=("// colgram-cg44-smart-bg-pause", "// colgram-cg44-raw-bg-pause"),
    )
    screen_rx = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "ScreenReceiver.java"
    )
    if os.path.exists(screen_rx):
        with open(screen_rx, "r", encoding="utf-8", errors="ignore") as _srf:
            _screen_rx_txt = _srf.read()
        _patch_eol_variants(
            eol_patch_fn,
            screen_rx,
            [
                """    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent.getAction().equals(Intent.ACTION_SCREEN_OFF)) {""",
            ],
            """    @Override
    public void onReceive(Context context, Intent intent) {
        // colgram-cg41-screen-receiver-null-guard
        if (intent == null || intent.getAction() == null) {
            return;
        }
        String colgramAction = intent.getAction();
        if (Intent.ACTION_SCREEN_OFF.equals(colgramAction)) {""",
            "ScreenReceiver.java null-guard intent and action (CG41)",
        )
        _patch_eol_variants(
            eol_patch_fn,
            screen_rx,
            [
                """            try {
                org.colgram.core.ColgramProxyManager.onScreenTurnedOff();
            } catch (Throwable ignored) {}
        } else if (intent.getAction().equals(Intent.ACTION_SCREEN_ON)) {""",
                """            ConnectionsManager.getInstance(UserConfig.selectedAccount).setAppPaused(true, true);
            ApplicationLoader.isScreenOn = false;
            try {
                org.colgram.core.ColgramProxyManager.onScreenTurnedOff();
            } catch (Throwable ignored) {}
        } else if (intent.getAction().equals(Intent.ACTION_SCREEN_ON)) {""",
                """            ConnectionsManager.getInstance(UserConfig.selectedAccount).setAppPaused(true, true);
            ApplicationLoader.isScreenOn = false;
        } else if (intent.getAction().equals(Intent.ACTION_SCREEN_ON)) {""",
            ],
            """            try {
                org.colgram.core.ColgramProxyManager.onScreenTurnedOff();
            } catch (Throwable ignored) {}
        } else if (Intent.ACTION_SCREEN_ON.equals(colgramAction)) {""" if "for (int colgramAcc = 0; colgramAcc < UserConfig.MAX_ACCOUNT_COUNT; colgramAcc++)" in _screen_rx_txt else """            ApplicationLoader.isScreenOn = false;
            for (int colgramAcc = 0; colgramAcc < UserConfig.MAX_ACCOUNT_COUNT; colgramAcc++) {
                if (colgramAcc == UserConfig.selectedAccount) continue;
                try {
                    if (UserConfig.getInstance(colgramAcc).isClientActivated()) {
                        ConnectionsManager.getInstance(colgramAcc).setAppPaused(true, true);
                    }
                } catch (Throwable ignored) {}
            }
            ConnectionsManager.getInstance(UserConfig.selectedAccount).setAppPaused(true, true);
            ApplicationLoader.isScreenOn = false;
            try {
                org.colgram.core.ColgramProxyManager.onScreenTurnedOff();
            } catch (Throwable ignored) {}
        } else if (Intent.ACTION_SCREEN_ON.equals(colgramAction)) {""",
            "ScreenReceiver.java notify ColgramProxyManager.onScreenTurnedOff and pause all accounts on ACTION_SCREEN_OFF",
            superseded_marker="// colgram-cg64-screen-off-cryocore",
        )
        _patch_eol_variants(
            eol_patch_fn,
            screen_rx,
            [
                """            ConnectionsManager.getInstance(UserConfig.selectedAccount).setAppPaused(false, true);
            ApplicationLoader.isScreenOn = true;
            try {
                org.colgram.core.ColgramProxyManager.onScreenTurnedOn();
            } catch (Throwable ignored) {}
        }""",
                """            ConnectionsManager.getInstance(UserConfig.selectedAccount).setAppPaused(false, true);
            ApplicationLoader.isScreenOn = true;
        }""",
            ],
            """            ApplicationLoader.isScreenOn = true;
            for (int colgramAcc = 0; colgramAcc < UserConfig.MAX_ACCOUNT_COUNT; colgramAcc++) {
                if (colgramAcc == UserConfig.selectedAccount) continue;
                try {
                    if (UserConfig.getInstance(colgramAcc).isClientActivated()) {
                        ConnectionsManager.getInstance(colgramAcc).setAppPaused(false, true);
                    }
                } catch (Throwable ignored) {}
            }
            ConnectionsManager.getInstance(UserConfig.selectedAccount).setAppPaused(false, true);
            ApplicationLoader.isScreenOn = true;
            try {
                org.colgram.core.ColgramProxyManager.onScreenTurnedOn();
            } catch (Throwable ignored) {}
        }""",
            "ScreenReceiver.java wake all activated accounts and keep onScreenTurnedOn hook on ACTION_SCREEN_ON",
            superseded_marker="// colgram-cg64-screen-on-cryocore",
        )

        _patch_eol_variants(
            eol_patch_fn,
            screen_rx,
            [
                """            try {
                org.colgram.core.ColgramProxyManager.onScreenTurnedOff();
            } catch (Throwable ignored) {}
        } else if (Intent.ACTION_SCREEN_ON.equals(colgramAction)) {""",
            ],
            """            // colgram-cg64-screen-off-cryocore
            try {
                org.colgram.core.ColgramProxyManager.onScreenTurnedOff();
            } catch (Throwable ignored) {}
            try {
                org.telegram.ui.bots.BotWebViewSheet.colgramSetHostPaused(true);
            } catch (Throwable ignored) {}
            try {
                org.telegram.ui.ColgramFloatWindowManager.setHostPaused(true);
            } catch (Throwable ignored) {}
            try {
                if (org.telegram.ui.ArticleViewer.hasInstance()) {
                    org.telegram.ui.ArticleViewer.getInstance().colgramSetHostPaused(true);
                }
            } catch (Throwable ignored) {}
            try {
                ImageLoader.getInstance().colgramSoftTrimMemory(25);
            } catch (Throwable ignored) {}
            for (int colgramWalAcc = 0; colgramWalAcc < UserConfig.MAX_ACCOUNT_COUNT; colgramWalAcc++) {
                try {
                    if (UserConfig.getInstance(colgramWalAcc).isClientActivated()) {
                        MessagesStorage.getInstance(colgramWalAcc).colgramScheduleWalCheckpointIfIdle(true);
                    }
                } catch (Throwable ignored) {}
            }
        } else if (Intent.ACTION_SCREEN_ON.equals(colgramAction)) {""",
            "ScreenReceiver.java CG64 pause WebViews, soft-trim ImageLoader 25% & schedule WAL checkpoint on ACTION_SCREEN_OFF",
            superseded_marker="// colgram-cg64-screen-off-cryocore",
        )
        _patch_eol_variants(
            eol_patch_fn,
            screen_rx,
            [
                """            try {
                org.colgram.core.ColgramProxyManager.onScreenTurnedOn();
            } catch (Throwable ignored) {}
        }""",
            ],
            """            // colgram-cg64-screen-on-cryocore
            try {
                org.colgram.core.ColgramProxyManager.onScreenTurnedOn();
            } catch (Throwable ignored) {}
            try {
                MediaController.getInstance().colgramSyncProgressOnResume();
            } catch (Throwable ignored) {}
        }""",
            "ScreenReceiver.java CG64 sync MediaController progress immediately on ACTION_SCREEN_ON",
            superseded_marker="// colgram-cg64-screen-on-cryocore",
        )

    # CG43 + CG64: Native tgnet ConnectionsManager.cpp wake ping + epoch-aligned push pings + bg pacing
    # Telegram 13.5.0+ replaced the C++ socket engine with Rust mtproto-engine (ConnectionsManagerEngine.cpp),
    # and Colgram ships the prebuilt official native .so bundle (externalNativeBuild stripped).
    cpp_path = os.path.join(repo_path, "TMessagesProj", "jni", "tgnet", "ConnectionsManager.cpp")
    cpp_rust_only = os.path.isfile(os.path.join(repo_path, "TMessagesProj", "jni", "tgnet", "ConnectionsManagerEngine.cpp"))
    if os.path.isfile(cpp_path) and not cpp_rust_only:
        _patch_eol_variants(
            eol_patch_fn,
            cpp_path,
            [
                """        if (!networkPaused) {
            for (auto & datacenter : datacenters) {
                if (datacenter.second->isHandshaking(false)) {
                    datacenter.second->createGenericConnection()->connect();
                } else if (datacenter.second->isHandshaking(true)) {
                    datacenter.second->createGenericMediaConnection()->connect();
                }
            }
        }""",
            ],
            """        if (!networkPaused) {
            for (auto & datacenter : datacenters) {
                if (datacenter.second->isHandshaking(false)) {
                    datacenter.second->createGenericConnection()->connect();
                } else if (datacenter.second->isHandshaking(true)) {
                    datacenter.second->createGenericMediaConnection()->connect();
                }
            }
            // colgram-cg43-wake-ping-main-dc
            if (!partial && !sendingPing && llabs(getCurrentTimeMonotonicMillis() - lastPingTime) >= 5000) {
                Datacenter *dc = getDatacenterWithId(currentDatacenterId);
                if (dc != nullptr) {
                    Connection *genericConn = dc->getGenericConnection(false, 0);
                    if (genericConn != nullptr && genericConn->getConnectionToken() != 0) {
                        sendPing(dc, false);
                    }
                }
            }
        }""",
            "ConnectionsManager.cpp CG43 send wake ping on full resumeNetwork when Main-DC generic connection is idle >=5s",
            superseded_marker="// colgram-cg43-wake-ping-main-dc",
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            cpp_path,
            [
                "static bool done = false;",
            ],
            """static bool done = false;
// colgram-cg64-tgnet-epoch-state
static std::atomic<int64_t> colgramSharedPushEpochMs{0};
static int64_t colgramLastOnUpdateMs[MAX_ACCOUNT_COUNT] = {0};""",
            "ConnectionsManager.cpp CG64 shared monotonic push epoch and per-account bg onUpdate clock",
            superseded_marker="// colgram-cg64-tgnet-epoch-state",
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            cpp_path,
            [
                """        if (llabs(now - lastPushPingTime) >= nextPingTimeOffset) {
            if (LOGS_ENABLED) DEBUG_D("time for push ping");
            // colgram-cg64-epoch-aligned-push-ping
            int32_t colgramBasePeriod = (networkPaused && currentNetworkType != NETWORK_TYPE_WIFI) ? 240000 : 180000;
            int64_t colgramEpoch = colgramSharedPushEpochMs.load(std::memory_order_relaxed);
            if (colgramEpoch <= 0 || now < colgramEpoch || (now - colgramEpoch) > 15000) {
                colgramSharedPushEpochMs.store(now, std::memory_order_relaxed);
                lastPushPingTime = now;
            } else {
                lastPushPingTime = colgramEpoch;
            }
            nextPingTimeOffset = colgramBasePeriod;
            if (datacenter != nullptr) {
                sendPing(datacenter, true);
            }
        }""",
                """        if (llabs(now - lastPushPingTime) >= nextPingTimeOffset) {
            if (LOGS_ENABLED) DEBUG_D("time for push ping");
            lastPushPingTime = now;
            uint8_t offset;
            RAND_bytes(&offset, 1);
            nextPingTimeOffset = 60000 * 3 + (offset % 40) - 20;
            if (datacenter != nullptr) {
                sendPing(datacenter, true);
            }
        }""",
            ],
            """        if (llabs(now - lastPushPingTime) >= nextPingTimeOffset) {
            if (LOGS_ENABLED) DEBUG_D("time for push ping");
            // colgram-cg64-epoch-aligned-push-ping
            // colgram-cg647-epoch-push-ping-90-120
            int32_t colgramBasePeriod = (networkPaused && currentNetworkType != NETWORK_TYPE_WIFI) ? 120000 : 90000;
            int64_t colgramEpoch = colgramSharedPushEpochMs.load(std::memory_order_relaxed);
            if (colgramEpoch <= 0 || now < colgramEpoch || (now - colgramEpoch) > 15000) {
                colgramSharedPushEpochMs.store(now, std::memory_order_relaxed);
                lastPushPingTime = now;
            } else {
                lastPushPingTime = colgramEpoch;
            }
            nextPingTimeOffset = colgramBasePeriod;
            if (datacenter != nullptr) {
                sendPing(datacenter, true);
            }
        }""",
            "ConnectionsManager.cpp CG64.7 align lastPushPingTime across all accounts to shared monotonic epoch (90s Wi-Fi / 120s screen-off cell)",
            superseded_marker="// colgram-cg647-epoch-push-ping-90-120",
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            cpp_path,
            [
                """    if (delegate != nullptr) {
        delegate->onUpdate(instanceNum);
    }
    if (engineMode) {
        engineCheckReachability();
    }
    if (datacenter != nullptr && engineMode) {
        // The engine pings and makes temporary keys itself.
        if (datacenter->hasPermanentAuthKey()) {
            if (abs((int32_t) (now / 1000) - lastDcUpdateTime) >= DC_UPDATE_TIME) {
                updateDcSettings(0, false, false);
            }
            processRequestQueue(0, 0);
        } else {
            engineMakeAuthKey(datacenter);
        }
    } else if (datacenter != nullptr) {
        if (datacenter->hasAuthKey(ConnectionTypeGeneric, 1)) {
            if (llabs(now - lastPingTime) >= (testBackend ? 2000 : 19000)) {
                lastPingTime = now;
                sendPing(datacenter, false);
            }""",
                """    // colgram-cg64-bg-pace-update-and-ping
    bool colgramBgPausedNotSleeping = (lastPauseTime != 0 && !networkPaused);
    if (delegate != nullptr) {
        int32_t colgramAccSlot = (instanceNum >= 0 && instanceNum < MAX_ACCOUNT_COUNT) ? instanceNum : 0;
        if (!colgramBgPausedNotSleeping || llabs(now - colgramLastOnUpdateMs[colgramAccSlot]) >= 5000) {
            colgramLastOnUpdateMs[colgramAccSlot] = now;
            delegate->onUpdate(instanceNum);
        }
    }
    if (datacenter != nullptr) {
        if (datacenter->hasAuthKey(ConnectionTypeGeneric, 1)) {
            int64_t colgramPingPeriod = testBackend ? 2000 : (colgramBgPausedNotSleeping ? 45000 : 19000);
            if (llabs(now - lastPingTime) >= colgramPingPeriod) {
                lastPingTime = now;
                sendPing(datacenter, false);
            }""",
                """    if (delegate != nullptr) {
        delegate->onUpdate(instanceNum);
    }
    if (datacenter != nullptr) {
        if (datacenter->hasAuthKey(ConnectionTypeGeneric, 1)) {
            if (llabs(now - lastPingTime) >= (testBackend ? 2000 : 19000)) {
                lastPingTime = now;
                sendPing(datacenter, false);
            }""",
            ],
            """    // colgram-cg64-bg-pace-update-and-ping
    // colgram-cg647-bg-pace-ping-30s
    bool colgramBgPausedNotSleeping = (lastPauseTime != 0 && !networkPaused);
    if (delegate != nullptr) {
        int32_t colgramAccSlot = (instanceNum >= 0 && instanceNum < MAX_ACCOUNT_COUNT) ? instanceNum : 0;
        if (!colgramBgPausedNotSleeping || llabs(now - colgramLastOnUpdateMs[colgramAccSlot]) >= 5000) {
            colgramLastOnUpdateMs[colgramAccSlot] = now;
            delegate->onUpdate(instanceNum);
        }
    }
    if (engineMode) {
        engineCheckReachability();
    }
    if (datacenter != nullptr && engineMode) {
        // The engine pings and makes temporary keys itself.
        if (datacenter->hasPermanentAuthKey()) {
            if (abs((int32_t) (now / 1000) - lastDcUpdateTime) >= DC_UPDATE_TIME) {
                updateDcSettings(0, false, false);
            }
            processRequestQueue(0, 0);
        } else {
            engineMakeAuthKey(datacenter);
        }
    } else if (datacenter != nullptr) {
        if (datacenter->hasAuthKey(ConnectionTypeGeneric, 1)) {
            int64_t colgramPingPeriod = testBackend ? 2000 : (colgramBgPausedNotSleeping ? 30000 : 19000);
            if (llabs(now - lastPingTime) >= colgramPingPeriod) {
                lastPingTime = now;
                sendPing(datacenter, false);
            }""",
            "ConnectionsManager.cpp CG64.7 pace onUpdate to 5s and Generic ping to 30s while appPaused && !networkPaused (keeping 19s FG)",
            superseded_marker="// colgram-cg647-bg-pace-ping-30s",
        )

    # 17. CG44: Eliminate UI-thread CountDownLatch.await() in SendMessagesHelper after sends.
    send_helper = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "SendMessagesHelper.java"
    )
    if os.path.isfile(send_helper):
        _safe_patch_eol_variants(
            eol_patch_fn,
            send_helper,
            [
                """                            if (!currentSchedule) {
                                // colgram-cg44-async-send-read-max
                                Integer value = getMessagesController().dialogs_read_outbox_max.get(newMsgObj.dialog_id);
                                if (value == null) {
                                    TLRPC.Dialog colgramOutDlg = getMessagesController().dialogs_dict.get(newMsgObj.dialog_id);
                                    if (colgramOutDlg != null && newMsgObj.out) {
                                        value = colgramOutDlg.read_outbox_max;
                                        getMessagesController().dialogs_read_outbox_max.put(newMsgObj.dialog_id, value);
                                    } else {
                                        value = 0;
                                        final boolean colgramOutFlag = newMsgObj.out;
                                        final long colgramOutDid = newMsgObj.dialog_id;
                                        Utilities.globalQueue.postRunnable(() -> {
                                            int dbMax = getMessagesStorage().getDialogReadMax(colgramOutFlag, colgramOutDid);
                                            getMessagesController().dialogs_read_outbox_max.putIfAbsent(colgramOutDid, dbMax);
                                        });
                                    }
                                }
                                newMsgObj.unread = value < newMsgObj.id;
                            }""",
                """                            if (!currentSchedule) {
                                Integer value = getMessagesController().dialogs_read_outbox_max.get(newMsgObj.dialog_id);
                                if (value == null) {
                                    value = getMessagesStorage().getDialogReadMax(newMsgObj.out, newMsgObj.dialog_id);
                                    getMessagesController().dialogs_read_outbox_max.put(newMsgObj.dialog_id, value);
                                }
                                newMsgObj.unread = value < newMsgObj.id;
                            }""",
            ],
            """                            if (!currentSchedule) {
                                // colgram-cg44-async-send-read-max
                                Integer value = getMessagesController().dialogs_read_outbox_max.get(newMsgObj.dialog_id);
                                if (value == null) {
                                    TLRPC.Dialog colgramOutDlg = getMessagesController().dialogs_dict.get(newMsgObj.dialog_id);
                                    if (colgramOutDlg != null && newMsgObj.out) {
                                        value = colgramOutDlg.read_outbox_max_id;
                                        getMessagesController().dialogs_read_outbox_max.put(newMsgObj.dialog_id, value);
                                    } else {
                                        value = 0;
                                        final boolean colgramOutFlag = newMsgObj.out;
                                        final long colgramOutDid = newMsgObj.dialog_id;
                                        Utilities.globalQueue.postRunnable(() -> {
                                            int dbMax = getMessagesStorage().getDialogReadMax(colgramOutFlag, colgramOutDid);
                                            getMessagesController().dialogs_read_outbox_max.putIfAbsent(colgramOutDid, dbMax);
                                        });
                                    }
                                }
                                newMsgObj.unread = value < newMsgObj.id;
                            }""",
            "SendMessagesHelper.java avoid synchronous CountDownLatch getDialogReadMax on UI thread (single send CG44)",
            superseded_marker="value = colgramOutDlg.read_outbox_max_id;\n                                        getMessagesController().dialogs_read_outbox_max.put(newMsgObj.dialog_id, value);",
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            send_helper,
            [
                """                                if (!currentSchedule) {
                                    // colgram-cg44-async-send-read-max-upd
                                    Integer value = getMessagesController().dialogs_read_outbox_max.get(message.dialog_id);
                                    if (value == null) {
                                        TLRPC.Dialog colgramOutDlg = getMessagesController().dialogs_dict.get(message.dialog_id);
                                        if (colgramOutDlg != null && message.out) {
                                            value = colgramOutDlg.read_outbox_max;
                                            getMessagesController().dialogs_read_outbox_max.put(message.dialog_id, value);
                                        } else {
                                            value = 0;
                                            final boolean colgramOutFlag = message.out;
                                            final long colgramOutDid = message.dialog_id;
                                            Utilities.globalQueue.postRunnable(() -> {
                                                int dbMax = getMessagesStorage().getDialogReadMax(colgramOutFlag, colgramOutDid);
                                                getMessagesController().dialogs_read_outbox_max.putIfAbsent(colgramOutDid, dbMax);
                                            });
                                        }
                                    }
                                    message.unread = value < message.id;
                                }""",
                """                                if (!currentSchedule) {
                                    Integer value = getMessagesController().dialogs_read_outbox_max.get(message.dialog_id);
                                    if (value == null) {
                                        value = getMessagesStorage().getDialogReadMax(message.out, message.dialog_id);
                                        getMessagesController().dialogs_read_outbox_max.put(message.dialog_id, value);
                                    }
                                    message.unread = value < message.id;
                                }""",
            ],
            """                                if (!currentSchedule) {
                                    // colgram-cg44-async-send-read-max-upd
                                    Integer value = getMessagesController().dialogs_read_outbox_max.get(message.dialog_id);
                                    if (value == null) {
                                        TLRPC.Dialog colgramOutDlg = getMessagesController().dialogs_dict.get(message.dialog_id);
                                        if (colgramOutDlg != null && message.out) {
                                            value = colgramOutDlg.read_outbox_max_id;
                                            getMessagesController().dialogs_read_outbox_max.put(message.dialog_id, value);
                                        } else {
                                            value = 0;
                                            final boolean colgramOutFlag = message.out;
                                            final long colgramOutDid = message.dialog_id;
                                            Utilities.globalQueue.postRunnable(() -> {
                                                int dbMax = getMessagesStorage().getDialogReadMax(colgramOutFlag, colgramOutDid);
                                                getMessagesController().dialogs_read_outbox_max.putIfAbsent(colgramOutDid, dbMax);
                                            });
                                        }
                                    }
                                    message.unread = value < message.id;
                                }""",
            "SendMessagesHelper.java avoid synchronous CountDownLatch getDialogReadMax on UI thread (Updates send CG44)",
            superseded_marker="value = colgramOutDlg.read_outbox_max_id;\n                                            getMessagesController().dialogs_read_outbox_max.put(message.dialog_id, value);",
        )

    # 18. CG44: Gate PhotoViewer adjacent 2MB video preload on cellular Smart/Ultra Saver.
    photo_viewer = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "PhotoViewer.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        photo_viewer,
        [
            """                            final TLRPC.Document document = messageObjectFinal.getDocument();
                            if (document != null) {
                                FileLoader.getInstance(currentAccount).loadFile(document, messageObjectFinal, FileLoader.PRIORITY_LOW, 10);
                            }""",
        ],
        """                            // colgram-cg44-photoviewer-preload-gate
                            final TLRPC.Document document = messageObjectFinal.getDocument();
                            if (document != null && !org.colgram.core.ColgramTrafficSaver.shouldBlockBackgroundPreload(
                                    true, true, false, false, document.size, ApplicationLoader.isConnectedToWiFi())) {
                                FileLoader.getInstance(currentAccount).loadFile(document, messageObjectFinal, FileLoader.PRIORITY_LOW, 10);
                            }""",
        "PhotoViewer.java skip adjacent cacheType=10 video preload when ColgramTrafficSaver blocks cellular preload (CG44)",
        superseded_marker="// colgram-cg44-photoviewer-preload-gate",
    )

    # 19. CG44: Suppress cellular profile video autoplay & ProfileGalleryView neighbor preload under Smart/Ultra Saver.
    profile_act = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ProfileActivity.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        profile_act,
        [
            """            if (avatarBig == null) {
                if (vectorAvatar != null) {
                    avatarImage.setImageDrawable(vectorAvatarThumbDrawable);
                } else if (videoThumbLocation != null && !user.photo.personal) {
                    avatarImage.getImageReceiver().setVideoThumbIsSame(true);
                    avatarImage.setImage(videoThumbLocation, "avatar", imageLocation, "50_50", thumbLocation, "50_50", avatarDrawable, user);
                } else {
                    avatarImage.setImage(videoLocation, ImageLoader.AUTOPLAY_FILTER, imageLocation, "100_100", thumbLocation, "50_50", avatarDrawable, user);
                }
            }""",
        ],
        """            if (avatarBig == null) {
                // colgram-cg44-profile-video-saver
                boolean colgramAllowProfileVideo = !org.colgram.core.ColgramTrafficSaver.isBlockProfileVideosEnabled(ApplicationLoader.applicationContext)
                        && !org.colgram.core.ColgramTrafficSaver.shouldBlockBackgroundPreload(
                                true, true, true, false, 0L, ApplicationLoader.isConnectedToWiFi());
                if (vectorAvatar != null) {
                    avatarImage.setImageDrawable(vectorAvatarThumbDrawable);
                } else if (colgramAllowProfileVideo && videoThumbLocation != null && !user.photo.personal) {
                    avatarImage.getImageReceiver().setVideoThumbIsSame(true);
                    avatarImage.setImage(videoThumbLocation, "avatar", imageLocation, "50_50", thumbLocation, "50_50", avatarDrawable, user);
                } else if (colgramAllowProfileVideo && videoLocation != null) {
                    avatarImage.setImage(videoLocation, ImageLoader.AUTOPLAY_FILTER, imageLocation, "100_100", thumbLocation, "50_50", avatarDrawable, user);
                } else {
                    avatarImage.setImage(imageLocation, "100_100", thumbLocation, "50_50", avatarDrawable, user);
                }
            }""",
        "ProfileActivity.java suppress cellular profile video autoplay for user avatar when ColgramTrafficSaver blocks it (CG44)",
        superseded_marker="// colgram-cg44-profile-video-saver",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        profile_act,
        [
            """            String filter;
            if (videoLocation != null && videoLocation.imageType == FileLoader.IMAGE_TYPE_ANIMATION) {
                filter = ImageLoader.AUTOPLAY_FILTER;
            } else {
                filter = null;
            }
            if (avatarBig == null && !isTopic) {
                avatarImage.setImage(videoLocation, filter, thumbLocation, "50_50", avatarDrawable, chat);
            }""",
        ],
        """            // colgram-cg44-profile-chat-video-saver
            boolean colgramAllowChatProfileVideo = !org.colgram.core.ColgramTrafficSaver.isBlockProfileVideosEnabled(ApplicationLoader.applicationContext)
                    && !org.colgram.core.ColgramTrafficSaver.shouldBlockBackgroundPreload(
                            true, true, true, false, 0L, ApplicationLoader.isConnectedToWiFi());
            String filter;
            ImageLocation colgramEffectiveVideo = colgramAllowChatProfileVideo ? videoLocation : imageLocation;
            if (colgramAllowChatProfileVideo && videoLocation != null && videoLocation.imageType == FileLoader.IMAGE_TYPE_ANIMATION) {
                filter = ImageLoader.AUTOPLAY_FILTER;
            } else {
                filter = colgramAllowChatProfileVideo ? null : "100_100";
            }
            if (avatarBig == null && !isTopic) {
                avatarImage.setImage(colgramEffectiveVideo, filter, thumbLocation, "50_50", avatarDrawable, chat);
            }""",
        "ProfileActivity.java suppress cellular profile video autoplay for chat avatar when ColgramTrafficSaver blocks it (CG44)",
        superseded_marker="// colgram-cg44-profile-chat-video-saver",
    )
    profile_gallery = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "ProfileGalleryView.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        profile_gallery,
        [
            """    private void loadNeighboringThumbs() {
        final int locationsCount = thumbsLocations.size();""",
        ],
        """    private void loadNeighboringThumbs() {
        // colgram-cg44-profile-gallery-saver
        if (org.colgram.core.ColgramTrafficSaver.shouldBlockBackgroundPreload(
                false, true, true, false, 0L, org.telegram.messenger.ApplicationLoader.isConnectedToWiFi())) {
            return;
        }
        final int locationsCount = thumbsLocations.size();""",
        "ProfileGalleryView.java skip offscreen neighbor avatar preload on cellular Smart/Ultra Saver (CG44)",
        superseded_marker="// colgram-cg44-profile-gallery-saver",
    )

    # 20. CG44: Stretch MediaDataController 1h metadata refreshes -> 12h on cellular Smart/Ultra Saver or throttled bg.
    if os.path.isfile(media_dc):
        _safe_patch_eol_variants(
            eol_patch_fn,
            media_dc,
            [
                """    public void checkStickers(int type) {
        if (!loadingStickers[type] && (!stickersLoaded[type] || Math.abs(System.currentTimeMillis() / 1000 - loadDate[type]) >= 60 * 60)) {
            loadStickers(type, true, false);
        }
    }

    public void checkReactions() {
        if (!isLoadingReactions && Math.abs(System.currentTimeMillis() / 1000 - reactionsUpdateDate) >= 60 * 60) {
            loadReactions(true, null);
        }
    }

    public void checkMenuBots(boolean atStart) {
        if (!isLoadingMenuBots && (atStart && !menuBotsUpdatedLocal || Math.abs(System.currentTimeMillis() / 1000 - menuBotsUpdateDate) >= 60 * 60)) {
            loadAttachMenuBots(true, false);
        }
    }

    public void checkPremiumPromo() {
        if (!isLoadingPremiumPromo && (premiumPromo == null || Math.abs(System.currentTimeMillis() / 1000 - premiumPromoUpdateDate) >= 60 * 60)) {
            loadPremiumPromo(true);
        }
    }""",
            ],
            """    // colgram-cg44-mdc-12h-backoff
    private static long colgramMetadataRefreshIntervalSec() {
        android.content.Context ctx = ApplicationLoader.applicationContext;
        if (!ApplicationLoader.isConnectedToWiFi()
                && (org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx)
                        || (ctx != null && org.colgram.core.ColgramOptimizer.shouldThrottleBackgroundWork(ctx)))) {
            return 12L * 60L * 60L;
        }
        return 60L * 60L;
    }

    public void checkStickers(int type) {
        if (!loadingStickers[type] && (!stickersLoaded[type] || Math.abs(System.currentTimeMillis() / 1000 - loadDate[type]) >= colgramMetadataRefreshIntervalSec())) {
            loadStickers(type, true, false);
        }
    }

    public void checkReactions() {
        if (!isLoadingReactions && Math.abs(System.currentTimeMillis() / 1000 - reactionsUpdateDate) >= colgramMetadataRefreshIntervalSec()) {
            loadReactions(true, null);
        }
    }

    public void checkMenuBots(boolean atStart) {
        if (!isLoadingMenuBots && (atStart && !menuBotsUpdatedLocal || Math.abs(System.currentTimeMillis() / 1000 - menuBotsUpdateDate) >= colgramMetadataRefreshIntervalSec())) {
            loadAttachMenuBots(true, false);
        }
    }

    public void checkPremiumPromo() {
        if (!isLoadingPremiumPromo && (premiumPromo == null || Math.abs(System.currentTimeMillis() / 1000 - premiumPromoUpdateDate) >= colgramMetadataRefreshIntervalSec())) {
            loadPremiumPromo(true);
        }
    }""",
            "MediaDataController.java add 12h cellular metadata refresh backoff helper for stickers/reactions/menubots/promo (CG44)",
            superseded_marker="// colgram-cg44-mdc-12h-backoff",
        )
        for _mdc_desc, _mdc_old, _mdc_new, _mdc_mark in (
            (
                "MediaDataController.java menu bots cache refresh backoff (CG44)",
                "        } else if (forceReload || Math.abs(System.currentTimeMillis() / 1000 - date) >= 60 * 60) {",
                "        } else if (forceReload || Math.abs(System.currentTimeMillis() / 1000 - date) >= colgramMetadataRefreshIntervalSec()) { // colgram-cg44-mdc-menubots",
                "// colgram-cg44-mdc-menubots",
            ),
            (
                "MediaDataController.java featured stickers/emoji refresh backoff (CG44)",
                """    public void checkFeaturedStickers() {
        if (!loadingFeaturedStickers[0] && (!featuredStickersLoaded[0] || Math.abs(System.currentTimeMillis() / 1000 - loadFeaturedDate[0]) >= 60 * 60)) {
            loadFeaturedStickers(false, true);
        }
    }

    public void checkFeaturedEmoji() {
        if (!loadingFeaturedStickers[1] && (!featuredStickersLoaded[1] || Math.abs(System.currentTimeMillis() / 1000 - loadFeaturedDate[1]) >= 60 * 60)) {
            loadFeaturedStickers(true, true);
        }
    }""",
                """    public void checkFeaturedStickers() {
        // colgram-cg44-mdc-featured
        if (!loadingFeaturedStickers[0] && (!featuredStickersLoaded[0] || Math.abs(System.currentTimeMillis() / 1000 - loadFeaturedDate[0]) >= colgramMetadataRefreshIntervalSec())) {
            loadFeaturedStickers(false, true);
        }
    }

    public void checkFeaturedEmoji() {
        if (!loadingFeaturedStickers[1] && (!featuredStickersLoaded[1] || Math.abs(System.currentTimeMillis() / 1000 - loadFeaturedDate[1]) >= colgramMetadataRefreshIntervalSec())) {
            loadFeaturedStickers(true, true);
        }
    }""",
                "// colgram-cg44-mdc-featured",
            ),
            (
                "MediaDataController.java recent stickers/gifs refresh backoff (CG44)",
                "                if (Math.abs(System.currentTimeMillis() - lastLoadTime) < 60 * 60 * 1000) {",
                "                if (Math.abs(System.currentTimeMillis() - lastLoadTime) < colgramMetadataRefreshIntervalSec() * 1000L) { // colgram-cg44-mdc-recents",
                "// colgram-cg44-mdc-recents",
            ),
            (
                "MediaDataController.java stickers cache age backoff (CG44)",
                "            if (cache && (res == null || Math.abs(System.currentTimeMillis() / 1000 - date) >= 60 * 60) || !cache && res == null && hash == 0) {",
                "            if (cache && (res == null || Math.abs(System.currentTimeMillis() / 1000 - date) >= colgramMetadataRefreshIntervalSec()) || !cache && res == null && hash == 0) { // colgram-cg44-mdc-stickerscache",
                "// colgram-cg44-mdc-stickerscache",
            ),
            (
                "MediaDataController.java emoji-keywords cache age backoff (CG44)",
                "            if (cache && (res == null || BuildVars.DEBUG_PRIVATE_VERSION || Math.abs(System.currentTimeMillis() / 1000 - date) >= 60 * 60) || !cache && res == null && hash == 0) {",
                "            if (cache && (res == null || BuildVars.DEBUG_PRIVATE_VERSION || Math.abs(System.currentTimeMillis() / 1000 - date) >= colgramMetadataRefreshIntervalSec()) || !cache && res == null && hash == 0) { // colgram-cg44-mdc-stickerset",
                "// colgram-cg44-mdc-stickerset",
            ),
            (
                "MediaDataController.java emoji keyword langs refresh backoff (CG44)",
                "                if (!BuildVars.DEBUG_VERSION && Math.abs(System.currentTimeMillis() - date) < 60 * 60 * 1000) {",
                "                if (!BuildVars.DEBUG_VERSION && Math.abs(System.currentTimeMillis() - date) < colgramMetadataRefreshIntervalSec() * 1000L) { // colgram-cg44-mdc-emojikw",
                "// colgram-cg44-mdc-emojikw",
            ),
        ):
            _safe_patch_eol_variants(eol_patch_fn, media_dc, [_mdc_old], _mdc_new, _mdc_desc, superseded_marker=_mdc_mark)

    # 21. CG44: C++ tgnet send-batching & socket I/O throughput/EOF fixes (Connection.cpp + ConnectionSocket.cpp).
    conn_cpp = os.path.join(repo_path, "TMessagesProj", "jni", "tgnet", "Connection.cpp")
    if os.path.isfile(conn_cpp):
        _safe_patch_eol_variants(
            eol_patch_fn,
            conn_cpp,
            [
                """#include "NativeByteBuffer.h"
#include "ByteArray.h\"""",
            ],
            """#include "NativeByteBuffer.h"
#include "ByteArray.h"
#include "ByteStream.h\"""",
            "Connection.cpp include ByteStream.h for deferred adjustWriteOp batching (CG44)",
            superseded_marker='#include "ByteStream.h"',
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            conn_cpp,
            [
                """    buffer->rewind();
    writeBuffer(buffer);
    buff->rewind();
    AES_ctr128_encrypt(buff->bytes(), buff->bytes(), buff->limit(), &encryptKey, encryptIv, encryptCount, &encryptNum);
    writeBuffer(buff);
    if (buffer2 != nullptr) {
        AES_ctr128_encrypt(buffer2->bytes(), buffer2->bytes(), buffer2->limit(), &encryptKey, encryptIv, encryptCount, &encryptNum);
        writeBuffer(buffer2);
    }""",
            ],
            """    // colgram-cg44-defer-adjust-write
    buffer->rewind();
    outgoingByteStream->append(buffer);
    buff->rewind();
    AES_ctr128_encrypt(buff->bytes(), buff->bytes(), buff->limit(), &encryptKey, encryptIv, encryptCount, &encryptNum);
    outgoingByteStream->append(buff);
    if (buffer2 != nullptr) {
        AES_ctr128_encrypt(buffer2->bytes(), buffer2->bytes(), buffer2->limit(), &encryptKey, encryptIv, encryptCount, &encryptNum);
        outgoingByteStream->append(buffer2);
    }
    adjustWriteOp();""",
            "Connection.cpp defer adjustWriteOp() until after all packet buffers are appended in sendData (CG44)",
            superseded_marker="// colgram-cg44-defer-adjust-write",
        )

    sock_cpp = os.path.join(repo_path, "TMessagesProj", "jni", "tgnet", "ConnectionSocket.cpp")
    if os.path.isfile(sock_cpp):
        _safe_patch_eol_variants(
            eol_patch_fn,
            sock_cpp,
            [
                """#ifdef DEBUG_VERSION
    int size = 4 * 1024 * 1024;
    if (setsockopt(socketFd, SOL_SOCKET, SO_SNDBUF, &size, sizeof(int))) {
        if (LOGS_ENABLED) DEBUG_E("connection(%p) set SO_SNDBUF failed", this);
    }
    if (setsockopt(socketFd, SOL_SOCKET, SO_RCVBUF, &size, sizeof(int))) {
        if (LOGS_ENABLED) DEBUG_E("connection(%p) set SO_RCVBUF failed", this);
    }
#endif""",
            ],
            """#ifdef DEBUG_VERSION
    int size = 4 * 1024 * 1024;
#else
    // colgram-cg44-release-sockbuf
    int size = 512 * 1024;
#endif
    if (setsockopt(socketFd, SOL_SOCKET, SO_SNDBUF, &size, sizeof(int))) {
        if (LOGS_ENABLED) DEBUG_E("connection(%p) set SO_SNDBUF failed", this);
    }
    if (setsockopt(socketFd, SOL_SOCKET, SO_RCVBUF, &size, sizeof(int))) {
        if (LOGS_ENABLED) DEBUG_E("connection(%p) set SO_RCVBUF failed", this);
    }""",
            "ConnectionSocket.cpp enable SO_SNDBUF/SO_RCVBUF socket buffer tuning in release builds (CG44)",
            superseded_marker="// colgram-cg44-release-sockbuf",
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            sock_cpp,
            [
                """                } else if (readCount == 0) {
                    break;
                }""",
            ],
            """                } else if (readCount == 0) {
                    // colgram-cg44-eof-close
                    closeSocket(1, -1);
                    if (LOGS_ENABLED) DEBUG_D("connection(%p) recv EOF", this);
                    return;
                }""",
            "ConnectionSocket.cpp close socket cleanly on recv EOF readCount == 0 (CG44)",
            superseded_marker="// colgram-cg44-eof-close",
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            sock_cpp,
            [
                """#include "TLSHello.h"
#include <random>""",
            ],
            """#include "TLSHello.h"
#include <random>
// colgram-cg45-tls-partial-write-helpers
#include <mutex>
#include <unordered_map>
#include <vector>

namespace {
struct ColgramPendingTlsRecord {
    std::vector<uint8_t> bytes;
    size_t offset = 0;
};

std::mutex colgramPendingTlsMutex;
std::unordered_map<const ConnectionSocket *, ColgramPendingTlsRecord> colgramPendingTlsMap;

inline bool colgramHasPendingTlsRecord(const ConnectionSocket *sock) {
    std::lock_guard<std::mutex> lock(colgramPendingTlsMutex);
    auto it = colgramPendingTlsMap.find(sock);
    return it != colgramPendingTlsMap.end() && it->second.offset < it->second.bytes.size();
}

inline void colgramClearPendingTlsRecord(const ConnectionSocket *sock) {
    std::lock_guard<std::mutex> lock(colgramPendingTlsMutex);
    colgramPendingTlsMap.erase(sock);
}
}""",
            "ConnectionSocket.cpp add per-socket partial fake-TLS record tracker helpers (CG45)",
            superseded_marker="// colgram-cg45-tls-partial-write-helpers",
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            sock_cpp,
            [
                """    if (tlsBuffer != nullptr) {
        tlsBuffer->reuse();
        tlsBuffer = nullptr;
    }
}

void ConnectionSocket::openConnection(std::string address, uint16_t port, std::string secret, bool ipv6, int32_t networkType) {""",
            ],
            """    if (tlsBuffer != nullptr) {
        tlsBuffer->reuse();
        tlsBuffer = nullptr;
    }
    // colgram-cg45-tls-dtor-clear
    colgramClearPendingTlsRecord(this);
}

void ConnectionSocket::openConnection(std::string address, uint16_t port, std::string secret, bool ipv6, int32_t networkType) {
    colgramClearPendingTlsRecord(this);""",
            "ConnectionSocket.cpp clear pending fake-TLS record state on destructor and openConnection (CG45)",
            superseded_marker="// colgram-cg45-tls-dtor-clear",
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            sock_cpp,
            [
                """    tlsState = 0;
    onConnectedSent = false;""",
            ],
            """    tlsState = 0;
    // colgram-cg45-tls-close-clear
    colgramClearPendingTlsRecord(this);
    onConnectedSent = false;""",
            "ConnectionSocket.cpp clear pending fake-TLS record state in closeSocket (CG45)",
            superseded_marker="// colgram-cg45-tls-close-clear",
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            sock_cpp,
            [
                """    if (proxyAuthState == 0 && (outgoingByteStream->hasData() || !onConnectedSent) || proxyAuthState == 1 || proxyAuthState == 3 || proxyAuthState == 5 || proxyAuthState == 10) {""",
            ],
            """    // colgram-cg45-tls-adjust-write-op
    if (proxyAuthState == 0 && (outgoingByteStream->hasData() || colgramHasPendingTlsRecord(this) || !onConnectedSent) || proxyAuthState == 1 || proxyAuthState == 3 || proxyAuthState == 5 || proxyAuthState == 10) {""",
            "ConnectionSocket.cpp keep EPOLLOUT armed while partial fake-TLS record tail remains unsent (CG45)",
            superseded_marker="// colgram-cg45-tls-adjust-write-op",
        )
        _safe_patch_eol_variants(
            eol_patch_fn,
            sock_cpp,
            [
                """                // colgram-cg44-drain-send-loop
                uint32_t remaining = buffer->remaining();
                if (remaining) {
                    ssize_t sentLength;
                    if (tlsState != 0) {
                        uint32_t totalSentPayload = 0;
                        while (remaining > 0) {
                            uint32_t chunk = remaining > 2878 ? 2878 : remaining;
                            size_t headersSize = 0;
                            uint8_t prevTlsState = tlsState;
                            if (tlsState == 1) {
                                static std::string header1 = std::string("\\x14\\x03\\x03\\x00\\x01\\x01", 6);
                                std::memcpy(tempBuffer->bytes, header1.data(), header1.size());
                                headersSize += header1.size();
                                tlsState = 2;
                            }
                            static std::string header2 = std::string("\\x17\\x03\\x03", 3);
                            std::memcpy(tempBuffer->bytes + headersSize, header2.data(), header2.size());
                            headersSize += header2.size();

                            tempBuffer->bytes[headersSize] = static_cast<uint8_t>((chunk >> 8) & 0xff);
                            tempBuffer->bytes[headersSize + 1] = static_cast<uint8_t>(chunk & 0xff);
                            headersSize += 2;

                            std::memcpy(tempBuffer->bytes + headersSize, buffer->bytes() + totalSentPayload, chunk);

                            sentLength = send(socketFd, tempBuffer->bytes, headersSize + chunk, 0);
                            if (sentLength < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                                tlsState = prevTlsState;
                                break;
                            }
                            if (sentLength < (ssize_t) headersSize) {
                                if (LOGS_ENABLED) DEBUG_E("connection(%p) send failed", this);
                                closeSocket(1, -1);
                                return;
                            }
                            if (ConnectionsManager::getInstance(instanceNum).delegate != nullptr) {
                                ConnectionsManager::getInstance(instanceNum).delegate->onBytesSent((int32_t) sentLength, currentNetworkType, instanceNum);
                            }
                            uint32_t payloadSent = (uint32_t) (sentLength - headersSize);
                            outgoingByteStream->discard(payloadSent);
                            totalSentPayload += payloadSent;
                            remaining -= payloadSent;
                            if (payloadSent < chunk) {
                                break;
                            }
                        }
                        adjustWriteOp();
                    } else {
                        uint32_t totalSent = 0;
                        while (remaining > 0) {
                            sentLength = send(socketFd, buffer->bytes() + totalSent, remaining, 0);
                            if (sentLength < 0) {
                                if (errno == EAGAIN || errno == EWOULDBLOCK) {
                                    break;
                                }
                                if (LOGS_ENABLED) DEBUG_D("connection(%p) send failed", this);
                                closeSocket(1, -1);
                                return;
                            }
                            if (sentLength == 0) {
                                break;
                            }
                            if (ConnectionsManager::getInstance(instanceNum).delegate != nullptr) {
                                ConnectionsManager::getInstance(instanceNum).delegate->onBytesSent((int32_t) sentLength, currentNetworkType, instanceNum);
                            }
                            outgoingByteStream->discard((uint32_t) sentLength);
                            totalSent += (uint32_t) sentLength;
                            remaining -= (uint32_t) sentLength;
                        }
                        adjustWriteOp();
                    }
                }""",
                """                uint32_t remaining = buffer->remaining();
                if (remaining) {
                    ssize_t sentLength;
                    if (tlsState != 0) {
                        if (remaining > 2878) {
                            remaining = 2878;
                        }
                        size_t headersSize = 0;
                        if (tlsState == 1) {
                            static std::string header1 = std::string("\\x14\\x03\\x03\\x00\\x01\\x01", 6);
                            std::memcpy(tempBuffer->bytes, header1.data(), header1.size());
                            headersSize += header1.size();
                            tlsState = 2;
                        }
                        static std::string header2 = std::string("\\x17\\x03\\x03", 3);
                        std::memcpy(tempBuffer->bytes + headersSize, header2.data(), header2.size());
                        headersSize += header2.size();

                        tempBuffer->bytes[headersSize] = static_cast<uint8_t>((remaining >> 8) & 0xff);
                        tempBuffer->bytes[headersSize + 1] = static_cast<uint8_t>(remaining & 0xff);
                        headersSize += 2;

                        std::memcpy(tempBuffer->bytes + headersSize, buffer->bytes(), remaining);

                        if ((sentLength = send(socketFd, tempBuffer->bytes, headersSize + remaining, 0)) < headersSize) {
                            if (LOGS_ENABLED) DEBUG_E("connection(%p) send failed", this);
                            closeSocket(1, -1);
                            return;
                        } else {
                            if (ConnectionsManager::getInstance(instanceNum).delegate != nullptr) {
                                ConnectionsManager::getInstance(instanceNum).delegate->onBytesSent((int32_t) sentLength, currentNetworkType, instanceNum);
                            }
                            outgoingByteStream->discard((uint32_t) (sentLength - headersSize));
                            adjustWriteOp();
                        }
                    } else {
                        if ((sentLength = send(socketFd, buffer->bytes(), remaining, 0)) < 0) {
                            if (LOGS_ENABLED) DEBUG_D("connection(%p) send failed", this);
                            closeSocket(1, -1);
                            return;
                        } else {
                            if (ConnectionsManager::getInstance(instanceNum).delegate != nullptr) {
                                ConnectionsManager::getInstance(instanceNum).delegate->onBytesSent((int32_t) sentLength, currentNetworkType, instanceNum);
                            }
                            outgoingByteStream->discard((uint32_t) sentLength);
                            adjustWriteOp();
                        }
                    }
                }""",
            ],
            """                // colgram-cg44-drain-send-loop
                // colgram-cg45-tls-partial-write-safe
                bool colgramTlsPendingReady = true;
                if (tlsState != 0) {
                    ColgramPendingTlsRecord pendingRec;
                    bool hasPending = false;
                    {
                        std::lock_guard<std::mutex> lock(colgramPendingTlsMutex);
                        auto it = colgramPendingTlsMap.find(this);
                        if (it != colgramPendingTlsMap.end()) {
                            pendingRec = std::move(it->second);
                            colgramPendingTlsMap.erase(it);
                            hasPending = pendingRec.offset < pendingRec.bytes.size();
                        }
                    }
                    if (hasPending) {
                        while (pendingRec.offset < pendingRec.bytes.size()) {
                            ssize_t tailSent = send(socketFd, pendingRec.bytes.data() + pendingRec.offset, pendingRec.bytes.size() - pendingRec.offset, 0);
                            if (tailSent < 0) {
                                if (errno == EAGAIN || errno == EWOULDBLOCK) {
                                    colgramTlsPendingReady = false;
                                    break;
                                }
                                if (LOGS_ENABLED) DEBUG_E("connection(%p) pending tls send failed", this);
                                closeSocket(1, -1);
                                return;
                            }
                            if (tailSent == 0) {
                                colgramTlsPendingReady = false;
                                break;
                            }
                            if (ConnectionsManager::getInstance(instanceNum).delegate != nullptr) {
                                ConnectionsManager::getInstance(instanceNum).delegate->onBytesSent((int32_t) tailSent, currentNetworkType, instanceNum);
                            }
                            pendingRec.offset += (size_t) tailSent;
                        }
                        if (!colgramTlsPendingReady && pendingRec.offset < pendingRec.bytes.size()) {
                            std::lock_guard<std::mutex> lock(colgramPendingTlsMutex);
                            colgramPendingTlsMap[this] = std::move(pendingRec);
                        }
                        if (!colgramTlsPendingReady) {
                            adjustWriteOp();
                        }
                    }
                }
                uint32_t remaining = colgramTlsPendingReady ? buffer->remaining() : 0;
                if (remaining) {
                    ssize_t sentLength;
                    if (tlsState != 0) {
                        uint32_t totalSentPayload = 0;
                        while (remaining > 0) {
                            uint32_t chunk = remaining > 2878 ? 2878 : remaining;
                            size_t headersSize = 0;
                            uint8_t prevTlsState = tlsState;
                            if (tlsState == 1) {
                                static std::string header1 = std::string("\\x14\\x03\\x03\\x00\\x01\\x01", 6);
                                std::memcpy(tempBuffer->bytes, header1.data(), header1.size());
                                headersSize += header1.size();
                                tlsState = 2;
                            }
                            static std::string header2 = std::string("\\x17\\x03\\x03", 3);
                            std::memcpy(tempBuffer->bytes + headersSize, header2.data(), header2.size());
                            headersSize += header2.size();

                            tempBuffer->bytes[headersSize] = static_cast<uint8_t>((chunk >> 8) & 0xff);
                            tempBuffer->bytes[headersSize + 1] = static_cast<uint8_t>(chunk & 0xff);
                            headersSize += 2;

                            std::memcpy(tempBuffer->bytes + headersSize, buffer->bytes() + totalSentPayload, chunk);

                            size_t recordTotal = headersSize + chunk;
                            sentLength = send(socketFd, tempBuffer->bytes, recordTotal, 0);
                            if (sentLength < 0) {
                                if (errno == EAGAIN || errno == EWOULDBLOCK) {
                                    tlsState = prevTlsState;
                                    break;
                                }
                                if (LOGS_ENABLED) DEBUG_E("connection(%p) send failed", this);
                                closeSocket(1, -1);
                                return;
                            }
                            if (sentLength == 0) {
                                tlsState = prevTlsState;
                                break;
                            }
                            if (ConnectionsManager::getInstance(instanceNum).delegate != nullptr) {
                                ConnectionsManager::getInstance(instanceNum).delegate->onBytesSent((int32_t) sentLength, currentNetworkType, instanceNum);
                            }
                            outgoingByteStream->discard(chunk);
                            totalSentPayload += chunk;
                            remaining -= chunk;
                            if ((size_t) sentLength < recordTotal) {
                                ColgramPendingTlsRecord partialRec;
                                partialRec.bytes.assign(tempBuffer->bytes + sentLength, tempBuffer->bytes + recordTotal);
                                partialRec.offset = 0;
                                {
                                    std::lock_guard<std::mutex> lock(colgramPendingTlsMutex);
                                    colgramPendingTlsMap[this] = std::move(partialRec);
                                }
                                break;
                            }
                        }
                        adjustWriteOp();
                    } else {
                        uint32_t totalSent = 0;
                        while (remaining > 0) {
                            sentLength = send(socketFd, buffer->bytes() + totalSent, remaining, 0);
                            if (sentLength < 0) {
                                if (errno == EAGAIN || errno == EWOULDBLOCK) {
                                    break;
                                }
                                if (LOGS_ENABLED) DEBUG_D("connection(%p) send failed", this);
                                closeSocket(1, -1);
                                return;
                            }
                            if (sentLength == 0) {
                                break;
                            }
                            if (ConnectionsManager::getInstance(instanceNum).delegate != nullptr) {
                                ConnectionsManager::getInstance(instanceNum).delegate->onBytesSent((int32_t) sentLength, currentNetworkType, instanceNum);
                            }
                            outgoingByteStream->discard((uint32_t) sentLength);
                            totalSent += (uint32_t) sentLength;
                            remaining -= (uint32_t) sentLength;
                        }
                        adjustWriteOp();
                    }
                }""",
            "ConnectionSocket.cpp track partial fake-TLS record tail across EPOLLOUT and drain plain send buffer safely (CG44+CG45)",
            superseded_marker="// colgram-cg45-tls-partial-write-safe",
        )


def apply_post_cg35(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    """Apply CG44 post-CG35 traffic saver, adaptive LiteMode, OTA & unordered send patches idempotently."""
    # 1. SendMessagesHelper.java: avoid RequestFlagInvokeAfter head-of-line stall on unordered reactions/edits/stickers.
    send_helper = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "SendMessagesHelper.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        send_helper,
        [
            """        // colgram-cg44-unordered-no-invoke-after
        }, null, ConnectionsManager.RequestFlagCanCompress | (((req instanceof TLRPC.TL_messages_sendReaction) || (req instanceof TLRPC.TL_messages_editMessage) || (msgObj != null && msgObj.isAnyKindOfSticker())) ? 0 : ConnectionsManager.RequestFlagInvokeAfter) | ((req instanceof TLRPC.TL_messages_sendMessage || req instanceof TLRPC.TL_messages_sendMedia || req instanceof TLRPC.TL_messages_sendMultiMedia || req instanceof TLRPC.TL_messages_editMessage || req instanceof TLRPC.TL_messages_forwardMessages || req instanceof TLRPC.TL_messages_sendReaction) ? ConnectionsManager.RequestFlagNeedQuickAck : 0), ConnectionsManager.DEFAULT_DATACENTER_ID, ConnectionsManager.ConnectionTypeGeneric, true);""",
            """        }, null, ConnectionsManager.RequestFlagCanCompress | ConnectionsManager.RequestFlagInvokeAfter | ((req instanceof TLRPC.TL_messages_sendMessage || req instanceof TLRPC.TL_messages_sendMedia || req instanceof TLRPC.TL_messages_sendMultiMedia || req instanceof TLRPC.TL_messages_editMessage || req instanceof TLRPC.TL_messages_forwardMessages || req instanceof TLRPC.TL_messages_sendReaction) ? ConnectionsManager.RequestFlagNeedQuickAck : 0), ConnectionsManager.DEFAULT_DATACENTER_ID, ConnectionsManager.ConnectionTypeGeneric, true);""",
            """        }, ConnectionsManager.RequestFlagCanCompress | ConnectionsManager.RequestFlagInvokeAfter | (req instanceof TLRPC.TL_messages_sendMessage ? ConnectionsManager.RequestFlagNeedQuickAck : 0));""",
            """        }, null, ConnectionsManager.RequestFlagCanCompress | ConnectionsManager.RequestFlagInvokeAfter);""",
        ],
        """        // colgram-cg44-unordered-no-invoke-after
        // colgram-cg68-keep-invoke-after-edits-stickers
        }, null, ConnectionsManager.RequestFlagCanCompress | ((req instanceof TLRPC.TL_messages_sendReaction) ? 0 : ConnectionsManager.RequestFlagInvokeAfter) | ((req instanceof TLRPC.TL_messages_sendMessage || req instanceof TLRPC.TL_messages_sendMedia || req instanceof TLRPC.TL_messages_sendMultiMedia || req instanceof TLRPC.TL_messages_editMessage || req instanceof TLRPC.TL_messages_forwardMessages || req instanceof TLRPC.TL_messages_sendReaction) ? ConnectionsManager.RequestFlagNeedQuickAck : 0), ConnectionsManager.DEFAULT_DATACENTER_ID, ConnectionsManager.ConnectionTypeGeneric, true);""",
        "SendMessagesHelper.java omit RequestFlagInvokeAfter only for unordered reactions (keep edit/sticker PTS ordered) (CG68)",
        superseded_marker="// colgram-cg68-keep-invoke-after-edits-stickers",
    )

    # CG68: Advance PTS immediately on stageQueue in SendMessagesHelper before bouncing to UI thread.
    _safe_patch_eol_variants(
        eol_patch_fn,
        send_helper,
        [
            """            } else {
                AndroidUtilities.runOnUIThread(() -> {

                    boolean currentSchedule = scheduled;
                    boolean isSentError = false;
                    if (error == null) {
                        final int oldId = newMsgObj.id;""",
        ],
        """            } else {
                // colgram-cg68-early-send-pts
                if (error == null && response instanceof TLRPC.TL_updateShortSentMessage) {
                    final TLRPC.TL_updateShortSentMessage colgramEarlyRes = (TLRPC.TL_updateShortSentMessage) response;
                    if (colgramEarlyRes.pts > 0) {
                        Utilities.stageQueue.postRunnable(() -> getMessagesController().processNewDifferenceParams(-1, colgramEarlyRes.pts, colgramEarlyRes.date, colgramEarlyRes.pts_count));
                    }
                }
                AndroidUtilities.runOnUIThread(() -> {

                    boolean currentSchedule = scheduled;
                    boolean isSentError = false;
                    if (error == null) {
                        final int oldId = newMsgObj.id;""",
        "SendMessagesHelper.java advance PTS on stageQueue before UI bounce (CG68)",
        superseded_marker="// colgram-cg68-early-send-pts",
    )

    # 2. MessagesStorage.java: skip colgramPreFilterSpamMentions & incoming plugin dispatch on outgoing-only putMessages batches.
    msg_storage = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesStorage.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        msg_storage,
        [
            """    public void putMessages(ArrayList<TLRPC.Message> messages, boolean withTransaction, boolean useQueue, boolean doNotUpdateDialogDate, int downloadMask, boolean ifNoLastMessage, int mode, long threadMessageId) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        if (useQueue) {
            storageQueue.postRunnable(() -> {
                if (mode == ChatActivity.MODE_DEFAULT) {
                    colgramPreFilterSpamMentions(messages);
                    colgramDispatchPlugins(messages);
                }
                putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);
            });
        } else {
            if (mode == ChatActivity.MODE_DEFAULT) {
                colgramPreFilterSpamMentions(messages);
                colgramDispatchPlugins(messages);
            }
            putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);
        }
    }""",
        ],
        """    // colgram-cg44-skip-outgoing-spam-plugins
    private static boolean colgramHasIncomingMessage(ArrayList<TLRPC.Message> messages) {
        if (messages == null) {
            return false;
        }
        for (int a = 0, n = messages.size(); a < n; a++) {
            TLRPC.Message m = messages.get(a);
            if (m != null && !m.out) {
                return true;
            }
        }
        return false;
    }

    public void putMessages(ArrayList<TLRPC.Message> messages, boolean withTransaction, boolean useQueue, boolean doNotUpdateDialogDate, int downloadMask, boolean ifNoLastMessage, int mode, long threadMessageId) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        final boolean colgramIncoming = mode == ChatActivity.MODE_DEFAULT && colgramHasIncomingMessage(messages);
        if (useQueue) {
            storageQueue.postRunnable(() -> {
                if (colgramIncoming) {
                    colgramPreFilterSpamMentions(messages);
                    colgramDispatchPlugins(messages);
                }
                putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);
            });
        } else {
            if (colgramIncoming) {
                colgramPreFilterSpamMentions(messages);
                colgramDispatchPlugins(messages);
            }
            putMessagesInternal(messages, withTransaction, doNotUpdateDialogDate, downloadMask, ifNoLastMessage, mode, threadMessageId);
        }
    }""",
        "MessagesStorage.putMessages skip incoming spam/plugin dispatch when batch is 100% outgoing (CG44)",
        superseded_marker="// colgram-cg44-skip-outgoing-spam-plugins",
    )

    # 3. DownloadController.java: wire ColgramTrafficSaver into processDownloadObjects & size/policy check.
    dl_ctrl = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "DownloadController.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        if (!isWifi && org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()) {
            return true;
        }""",
        ],
        """        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        // colgram-cg44-strict-saver-dl
        if (!isWifi && (org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                || org.colgram.core.ColgramTrafficSaver.isStrictDataSaverActive(ApplicationLoader.applicationContext))) {
            return true;
        }""",
        "DownloadController.isColgramAutoDownloadSizeOrPolicyBlocked sync with ColgramTrafficSaver.isStrictDataSaverActive (CG44)",
        superseded_marker="// colgram-cg44-strict-saver-dl",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """            if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                // colgram-cg44-downloadcontroller-trafficsaver
                if (downloadObject.parent instanceof MessageObject) {
                    if (isColgramAutoDownloadBlocked((MessageObject) downloadObject.parent, document.size)) {
                        continue;
                    }
                } else {
                    org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
                    boolean colgramWifiDl = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
                    boolean colgramFgDl = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
                    int colgramDlKind = type == AUTODOWNLOAD_TYPE_AUDIO
                            ? org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO
                            : (type == AUTODOWNLOAD_TYPE_VIDEO ? org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO : org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT);
                    boolean colgramDlPm = downloadObject.id > 0L;
                    boolean colgramDlAntiDel = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
                    if (org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(
                            colgramDlKind, document.size, colgramWifiDl, colgramFgDl, colgramDlPm, downloadObject.secret, colgramDlAntiDel)
                            || isColgramAutoDownloadSizeOrPolicyBlocked(FileLoader.getDocumentFileName(document), document.mime_type, document.size)) {
                        continue;
                    }
                }
                path = FileLoader.getAttachFileName(document);""",
            """            if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                if (isColgramAutoDownloadSizeOrPolicyBlocked(FileLoader.getDocumentFileName(document), document.mime_type, document.size)) {
                    continue;
                }
                path = FileLoader.getAttachFileName(document);""",
        ],
        """            if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                // colgram-cg44-downloadcontroller-trafficsaver-v2
                org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
                boolean colgramWifiDl = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
                boolean colgramFgDl = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
                int colgramDlKind = type == AUTODOWNLOAD_TYPE_AUDIO
                        ? org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO
                        : (type == AUTODOWNLOAD_TYPE_VIDEO ? org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO : org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT);
                boolean colgramDlPm = downloadObject.id > 0L;
                boolean colgramDlAntiDel = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
                if (org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(
                        colgramDlKind, document.size, colgramWifiDl, colgramFgDl, colgramDlPm, downloadObject.secret, colgramDlAntiDel)
                        || isColgramAutoDownloadSizeOrPolicyBlocked(FileLoader.getDocumentFileName(document), document.mime_type, document.size)) {
                    continue;
                }
                path = FileLoader.getAttachFileName(document);""",
        "DownloadController.processDownloadObjects enforce ColgramTrafficSaver while keeping Anti-Delete PM/TTL exempt (CG44)",
        superseded_marker="// colgram-cg44-downloadcontroller-trafficsaver-v2",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """            if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                // colgram-cg44-downloadcontroller-trafficsaver-v2
                org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
                boolean colgramWifiDl = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
                boolean colgramFgDl = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
                int colgramDlKind = type == AUTODOWNLOAD_TYPE_AUDIO
                        ? org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO
                        : (type == AUTODOWNLOAD_TYPE_VIDEO ? org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO : org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT);
                boolean colgramDlPm = downloadObject.id > 0L;
                boolean colgramDlAntiDel = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
                if (org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(
                        colgramDlKind, document.size, colgramWifiDl, colgramFgDl, colgramDlPm, downloadObject.secret, colgramDlAntiDel)
                        || isColgramAutoDownloadSizeOrPolicyBlocked(FileLoader.getDocumentFileName(document), document.mime_type, document.size)) {
                    continue;
                }
                path = FileLoader.getAttachFileName(document);""",
        ],
        """            if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                // colgram-cg44-downloadcontroller-trafficsaver-v2
                // colgram-cg47-dl-photo-gif-sticker-gate
                org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
                boolean colgramWifiDl = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
                boolean colgramFgDl = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
                int colgramDlKind;
                if (type == AUTODOWNLOAD_TYPE_AUDIO) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
                } else if (MessageObject.isRoundVideoDocument(document)) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
                } else if (MessageObject.isGifDocument(document)) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
                } else if (MessageObject.isAnimatedStickerDocument(document, true)
                        || MessageObject.isVideoStickerDocument(document)
                        || MessageObject.isStickerDocument(document)) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
                } else if (type == AUTODOWNLOAD_TYPE_VIDEO) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
                } else {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
                }
                boolean colgramDlPm = downloadObject.id > 0L;
                boolean colgramDlAntiDel = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
                if (org.colgram.core.ColgramTrafficSaver.canBlockAutoDownload(
                        colgramDlKind, document.size, colgramWifiDl, colgramFgDl, colgramDlPm, downloadObject.secret, colgramDlAntiDel)) {
                    String colgramPrefix = colgramDlKind == org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO
                            ? "video:" : (colgramDlKind == org.colgram.core.ColgramTrafficSaver.MEDIA_GIF ? "gif:" : "doc:");
                    org.colgram.core.ColgramTrafficSaver.recordBlockedOnce(
                            ApplicationLoader.applicationContext, colgramPrefix + document.id, document.size);
                    continue;
                }
                if (isColgramAutoDownloadSizeOrPolicyBlocked(FileLoader.getDocumentFileName(document), document.mime_type, document.size)) {
                    continue;
                }
                path = FileLoader.getAttachFileName(document);""",
        "DownloadController.processDownloadObjects classify GIF/RoundVideo/Sticker and dedupe blocked bytes (CG47)",
        superseded_marker="// colgram-cg47-dl-photo-gif-sticker-gate",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """            } else if (downloadObject.object instanceof TLRPC.Photo) {
                TLRPC.Photo photo = (TLRPC.Photo) downloadObject.object;
                photoSize = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize());
                path = FileLoader.getAttachFileName(photoSize);
            } else {""",
        ],
        """            } else if (downloadObject.object instanceof TLRPC.Photo) {
                TLRPC.Photo photo = (TLRPC.Photo) downloadObject.object;
                photoSize = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize());
                // colgram-cg47-dl-photo-gate
                if (photoSize != null) {
                    org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
                    boolean colgramWifiPh = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
                    boolean colgramFgPh = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
                    boolean colgramPmPh = downloadObject.id > 0L;
                    boolean colgramAntiDelPh = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
                    long colgramPhSize = photoSize.size > 0 ? photoSize.size : 0L;
                    String colgramPhName = FileLoader.getAttachFileName(photoSize);
                    if (org.colgram.core.ColgramTrafficSaver.canBlockAutoDownload(
                            org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO, colgramPhSize, colgramWifiPh, colgramFgPh, colgramPmPh, downloadObject.secret, colgramAntiDelPh)) {
                        org.colgram.core.ColgramTrafficSaver.recordBlockedOnce(
                                ApplicationLoader.applicationContext, "doc:photo:" + photo.id, colgramPhSize);
                        continue;
                    }
                    if (isColgramAutoDownloadSizeOrPolicyBlocked(colgramPhName, "image/jpeg", colgramPhSize)) {
                        continue;
                    }
                }
                path = FileLoader.getAttachFileName(photoSize);
            } else {""",
        "DownloadController.processDownloadObjects gate TLRPC.Photo via ColgramTrafficSaver & ColgramFileSafetyPolicy (CG47)",
        superseded_marker="// colgram-cg47-dl-photo-gate",
    )
    # CG47 Anti-Delete Seal: zero-gap background LTE + Traffic Saver preservation for PM/small-chat/TTL media,
    # accurate sent_0_<mid>_<did> peer classification (fixing downloadObject.id > 0L bug!), PRIORITY_NORMAL/HIGH
    # enqueue (bypassing FileLoaderPriorityQueue PRIORITY_VALUE_LOW pause), 20 MB safety ceiling, and auto-pin on finish.
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """    public static boolean isColgramBackgroundMeteredDietActive() {
        return (ApplicationLoader.mainInterfacePaused || !org.colgram.core.ColgramUiBridge.isAppInForeground())
                && ApplicationLoader.getAutodownloadNetworkType() != StatsController.TYPE_WIFI;
    }""",
        ],
        """    public static boolean isColgramBackgroundMeteredDietActive() {
        return (ApplicationLoader.mainInterfacePaused || !org.colgram.core.ColgramUiBridge.isAppInForeground())
                && ApplicationLoader.getAutodownloadNetworkType() != StatsController.TYPE_WIFI;
    }

    // colgram-cg47-antidelete-seal-helpers
    public void colgramTriggerAntiDeleteDownloads(int downloadMask) {
        newDownloadObjectsAvailable(downloadMask);
    }

    private static boolean colgramIsAntiDeleteMediaPreserveEnabled() {
        org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
        return org.colgram.core.ColgramConfig.isAntiDeleteEnabled()
                && org.colgram.core.ColgramTrafficSaver.isPreserveAntiDeleteMedia();
    }

    private static boolean colgramIsAntiDeleteMediaSafetyBlocked(String fileName, String mimeType, long size, boolean isWifi) {
        org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        return org.colgram.core.ColgramFileSafetyPolicy.assess(
                fileName, mimeType, size, isWifi, 20, 20, capBytes,
                org.colgram.core.ColgramShieldConfig.isMalwareDownloadShieldEnabled()).autoDownloadBlocked;
    }

    private static boolean colgramIsDownloadPmOrSmall(DownloadObject downloadObject) {
        if (downloadObject == null || downloadObject.parent == null) {
            return false;
        }
        Object colgramParent = downloadObject.parent;
        if (colgramParent instanceof TLRPC.Message) {
            TLRPC.Peer peer = ((TLRPC.Message) colgramParent).peer_id;
            return peer instanceof TLRPC.TL_peerUser || peer instanceof TLRPC.TL_peerChat;
        }
        if (colgramParent instanceof MessageObject) {
            MessageObject mo = (MessageObject) colgramParent;
            return mo.getDialogId() > 0L
                    || (mo.messageOwner != null && mo.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
        }
        if (colgramParent instanceof String) {
            String s = (String) colgramParent;
            if (s.startsWith("sent_")) {
                String[] parts = s.split("_");
                return parts.length >= 4 && "0".equals(parts[1]) && !"0".equals(parts[3]);
            }
        }
        return false;
    }

    private static long colgramParseDownloadDialogId(Object parent) {
        if (parent instanceof MessageObject) {
            return ((MessageObject) parent).getDialogId();
        }
        if (parent instanceof TLRPC.Message) {
            return MessageObject.getDialogId((TLRPC.Message) parent);
        }
        if (parent instanceof String) {
            String s = (String) parent;
            if (s.startsWith("sent_")) {
                String[] parts = s.split("_");
                if (parts.length >= 4) {
                    try {
                        return Long.parseLong(parts[3]);
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return 0L;
    }

    private static int colgramParseDownloadMessageId(Object parent) {
        if (parent instanceof MessageObject) {
            return ((MessageObject) parent).getId();
        }
        if (parent instanceof TLRPC.Message) {
            return ((TLRPC.Message) parent).id;
        }
        if (parent instanceof String) {
            String s = (String) parent;
            if (s.startsWith("sent_")) {
                String[] parts = s.split("_");
                if (parts.length >= 4) {
                    try {
                        return Integer.parseInt(parts[2]);
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return 0;
    }

    private boolean isColgramRawMessageAntiDeleteExempt(TLRPC.Message message, TLRPC.MessageMedia media) {
        if (message == null || !colgramIsAntiDeleteMediaPreserveEnabled()) {
            return false;
        }
        TLRPC.Document doc = media != null ? media.document : MessageObject.getDocument(message);
        TLRPC.MessageMedia effMedia = media != null ? media : message.media;
        long sz = media != null ? MessageObject.getMediaSize(media) : MessageObject.getMessageSize(message);
        boolean pmOrSmall = message.peer_id instanceof TLRPC.TL_peerUser
                || message.peer_id instanceof TLRPC.TL_peerChat;
        boolean ttl = message.ttl > 0 || (effMedia != null && effMedia.ttl_seconds > 0);
        int kind;
        if (MessageObject.isVoiceDocument(doc)) {
            kind = org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
        } else if (MessageObject.isRoundVideoDocument(doc)) {
            kind = org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
        } else if (MessageObject.isGifDocument(doc)) {
            kind = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
        } else if (doc != null && ("application/x-tgsticker".equals(doc.mime_type) || "video/webm".equals(doc.mime_type))) {
            kind = org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
        } else if (MessageObject.isVideoDocument(doc)) {
            kind = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
        } else if (effMedia instanceof TLRPC.TL_messageMediaPhoto) {
            kind = org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO;
        } else {
            kind = org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
        }
        return org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(kind, sz, pmOrSmall, ttl, true);
    }""",
        "DownloadController add CG47 Anti-Delete seal helpers for sent_0 peer classification and 20 MB safety gate",
        superseded_marker="// colgram-cg47-antidelete-seal-helpers",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """        if (org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                colgramKind, sz, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                    ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
            return org.colgram.core.ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                    name, mime, sz, colgramWifi, capBytes);
        }
        return isColgramAutoDownloadSizeOrPolicyBlocked(name, mime, sz);
    }

    private boolean isColgramRawMessageBlocked(TLRPC.Message message, TLRPC.MessageMedia media) {""",
        ],
        """        if (org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                colgramKind, sz, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            // colgram-cg47-exempt-20mb-msgobj
            return colgramIsAntiDeleteMediaSafetyBlocked(name, mime, sz, colgramWifi);
        }
        return isColgramAutoDownloadSizeOrPolicyBlocked(name, mime, sz);
    }

    private boolean isColgramRawMessageBlocked(TLRPC.Message message, TLRPC.MessageMedia media) {""",
        "DownloadController.isColgramAutoDownloadBlocked use 20 MB Anti-Delete safety cap",
        superseded_marker="// colgram-cg47-exempt-20mb-msgobj",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """        if (org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                colgramKind, sz, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                    ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
            return org.colgram.core.ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                    name, mime, sz, colgramWifi, capBytes);
        }
        return isColgramAutoDownloadSizeOrPolicyBlocked(name, mime, sz);
    }

    public boolean canDownloadMedia(MessageObject messageObject) {""",
        ],
        """        if (org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                colgramKind, sz, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            // colgram-cg47-exempt-20mb-raw
            return colgramIsAntiDeleteMediaSafetyBlocked(name, mime, sz, colgramWifi);
        }
        return isColgramAutoDownloadSizeOrPolicyBlocked(name, mime, sz);
    }

    public boolean canDownloadMedia(MessageObject messageObject) {""",
        "DownloadController.isColgramRawMessageBlocked use 20 MB Anti-Delete safety cap",
        superseded_marker="// colgram-cg47-exempt-20mb-raw",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """    public int canDownloadMedia(TLRPC.Message message) {
        if (isColgramRawMessageBlocked(message, null)) {
            return 0;
        }
        if (message == null || message.media instanceof TLRPC.TL_messageMediaStory) {""",
        ],
        """    public int canDownloadMedia(TLRPC.Message message) {
        if (isColgramRawMessageBlocked(message, null)) {
            return 0;
        }
        // colgram-cg47-candl-msg-antidelete
        if (isColgramRawMessageAntiDeleteExempt(message, null)) {
            return 1;
        }
        if (message == null || message.media instanceof TLRPC.TL_messageMediaStory) {""",
        "DownloadController.canDownloadMedia(Message) allow Anti-Delete exempt PM/small-chat/TTL media past mobile/roaming caps",
        superseded_marker="// colgram-cg47-candl-msg-antidelete",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """    public int canDownloadMedia(TLRPC.Message message, TLRPC.MessageMedia media) {
        if (isColgramRawMessageBlocked(message, media)) {
            return 0;
        }
        if (message == null || media instanceof TLRPC.TL_messageMediaStory) {""",
        ],
        """    public int canDownloadMedia(TLRPC.Message message, TLRPC.MessageMedia media) {
        if (isColgramRawMessageBlocked(message, media)) {
            return 0;
        }
        // colgram-cg47-candl-media-antidelete
        if (isColgramRawMessageAntiDeleteExempt(message, media)) {
            return 1;
        }
        if (message == null || media instanceof TLRPC.TL_messageMediaStory) {""",
        "DownloadController.canDownloadMedia(Message, MessageMedia) allow Anti-Delete exempt PM/small-chat/TTL media past mobile/roaming caps",
        superseded_marker="// colgram-cg47-candl-media-antidelete",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """    protected void processDownloadObjects(int type, ArrayList<DownloadObject> objects) {
        if (objects.isEmpty() || isColgramBackgroundMeteredDietActive()) {
            return;
        }
        ArrayList<DownloadObject> queue;
        if (type == AUTODOWNLOAD_TYPE_PHOTO) {
            queue = photoDownloadQueue;
        } else if (type == AUTODOWNLOAD_TYPE_AUDIO) {
            queue = audioDownloadQueue;
        } else if (type == AUTODOWNLOAD_TYPE_VIDEO) {
            queue = videoDownloadQueue;
        } else {
            queue = documentDownloadQueue;
        }
        for (int a = 0; a < objects.size(); a++) {
            DownloadObject downloadObject = objects.get(a);
            String path;
            TLRPC.PhotoSize photoSize = null;
            if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                // colgram-cg44-downloadcontroller-trafficsaver-v2
                // colgram-cg47-dl-photo-gif-sticker-gate
                org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
                boolean colgramWifiDl = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
                boolean colgramFgDl = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
                int colgramDlKind;
                if (type == AUTODOWNLOAD_TYPE_AUDIO) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
                } else if (MessageObject.isRoundVideoDocument(document)) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
                } else if (MessageObject.isGifDocument(document)) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
                } else if (MessageObject.isAnimatedStickerDocument(document, true)
                        || MessageObject.isVideoStickerDocument(document)
                        || MessageObject.isStickerDocument(document)) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
                } else if (type == AUTODOWNLOAD_TYPE_VIDEO) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
                } else {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
                }
                boolean colgramDlPm = downloadObject.id > 0L;
                boolean colgramDlAntiDel = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
                if (org.colgram.core.ColgramTrafficSaver.canBlockAutoDownload(
                        colgramDlKind, document.size, colgramWifiDl, colgramFgDl, colgramDlPm, downloadObject.secret, colgramDlAntiDel)) {
                    String colgramPrefix = colgramDlKind == org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO
                            ? "video:" : (colgramDlKind == org.colgram.core.ColgramTrafficSaver.MEDIA_GIF ? "gif:" : "doc:");
                    org.colgram.core.ColgramTrafficSaver.recordBlockedOnce(
                            ApplicationLoader.applicationContext, colgramPrefix + document.id, document.size);
                    continue;
                }
                if (isColgramAutoDownloadSizeOrPolicyBlocked(FileLoader.getDocumentFileName(document), document.mime_type, document.size)) {
                    continue;
                }
                path = FileLoader.getAttachFileName(document);
            } else if (downloadObject.object instanceof TLRPC.Photo) {
                TLRPC.Photo photo = (TLRPC.Photo) downloadObject.object;
                photoSize = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize());
                // colgram-cg47-dl-photo-gate
                if (photoSize != null) {
                    org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
                    boolean colgramWifiPh = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
                    boolean colgramFgPh = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
                    boolean colgramPmPh = downloadObject.id > 0L;
                    boolean colgramAntiDelPh = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
                    long colgramPhSize = photoSize.size > 0 ? photoSize.size : 0L;
                    String colgramPhName = FileLoader.getAttachFileName(photoSize);
                    if (org.colgram.core.ColgramTrafficSaver.canBlockAutoDownload(
                            org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO, colgramPhSize, colgramWifiPh, colgramFgPh, colgramPmPh, downloadObject.secret, colgramAntiDelPh)) {
                        org.colgram.core.ColgramTrafficSaver.recordBlockedOnce(
                                ApplicationLoader.applicationContext, "doc:photo:" + photo.id, colgramPhSize);
                        continue;
                    }
                    if (isColgramAutoDownloadSizeOrPolicyBlocked(colgramPhName, "image/jpeg", colgramPhSize)) {
                        continue;
                    }
                }
                path = FileLoader.getAttachFileName(photoSize);
            } else {
                path = null;
            }
            if (path == null || downloadQueueKeys.containsKey(path)) {
                continue;
            }
            boolean added = true;
            if (photoSize != null) {
                TLRPC.Photo photo = (TLRPC.Photo) downloadObject.object;
                int cacheType;
                if (downloadObject.secret) {
                    cacheType = 2;
                } else if (downloadObject.forceCache) {
                    cacheType = 1;
                } else {
                    cacheType = 0;
                }
                getFileLoader().loadFile(ImageLocation.getForPhoto(photoSize, photo), downloadObject.parent, null, FileLoader.PRIORITY_LOW, cacheType);
            } else if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                getFileLoader().loadFile(document, downloadObject.parent, FileLoader.PRIORITY_LOW, downloadObject.secret ? 2 : 0, true);
            } else {
                added = false;
            }""",
        ],
        """    protected void processDownloadObjects(int type, ArrayList<DownloadObject> objects) {
        if (objects.isEmpty()) {
            return;
        }
        // colgram-cg47-antidelete-bg-dl-seal
        boolean colgramBgDiet = isColgramBackgroundMeteredDietActive();
        boolean colgramAntiDelActive = colgramIsAntiDeleteMediaPreserveEnabled();
        if (colgramBgDiet && !colgramAntiDelActive) {
            return;
        }
        ArrayList<DownloadObject> queue;
        if (type == AUTODOWNLOAD_TYPE_PHOTO) {
            queue = photoDownloadQueue;
        } else if (type == AUTODOWNLOAD_TYPE_AUDIO) {
            queue = audioDownloadQueue;
        } else if (type == AUTODOWNLOAD_TYPE_VIDEO) {
            queue = videoDownloadQueue;
        } else {
            queue = documentDownloadQueue;
        }
        for (int a = 0; a < objects.size(); a++) {
            DownloadObject downloadObject = objects.get(a);
            String path;
            TLRPC.PhotoSize photoSize = null;
            boolean colgramAntiDelExempt = false;
            if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                // colgram-cg44-downloadcontroller-trafficsaver-v2
                // colgram-cg47-dl-photo-gif-sticker-gate
                org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
                boolean colgramWifiDl = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
                boolean colgramFgDl = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
                int colgramDlKind;
                if (type == AUTODOWNLOAD_TYPE_AUDIO) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
                } else if (MessageObject.isRoundVideoDocument(document)) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
                } else if (MessageObject.isGifDocument(document)) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
                } else if (MessageObject.isAnimatedStickerDocument(document, true)
                        || MessageObject.isVideoStickerDocument(document)
                        || MessageObject.isStickerDocument(document)) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
                } else if (type == AUTODOWNLOAD_TYPE_VIDEO) {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
                } else {
                    colgramDlKind = org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
                }
                boolean colgramPmOrSmall = colgramIsDownloadPmOrSmall(downloadObject);
                boolean colgramDlAntiDel = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
                colgramAntiDelExempt = org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                        colgramDlKind, document.size, colgramPmOrSmall, downloadObject.secret, colgramDlAntiDel);
                if (colgramAntiDelExempt) {
                    if (colgramIsAntiDeleteMediaSafetyBlocked(
                            FileLoader.getDocumentFileName(document), document.mime_type, document.size, colgramWifiDl)) {
                        continue;
                    }
                } else {
                    if (colgramBgDiet) {
                        continue;
                    }
                    if (org.colgram.core.ColgramTrafficSaver.canBlockAutoDownload(
                            colgramDlKind, document.size, colgramWifiDl, colgramFgDl, colgramPmOrSmall, downloadObject.secret, colgramDlAntiDel)) {
                        String colgramPrefix = colgramDlKind == org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO
                                ? "video:" : (colgramDlKind == org.colgram.core.ColgramTrafficSaver.MEDIA_GIF ? "gif:" : "doc:");
                        org.colgram.core.ColgramTrafficSaver.recordBlockedOnce(
                                ApplicationLoader.applicationContext, colgramPrefix + document.id, document.size);
                        continue;
                    }
                    if (isColgramAutoDownloadSizeOrPolicyBlocked(FileLoader.getDocumentFileName(document), document.mime_type, document.size)) {
                        continue;
                    }
                }
                path = FileLoader.getAttachFileName(document);
            } else if (downloadObject.object instanceof TLRPC.Photo) {
                TLRPC.Photo photo = (TLRPC.Photo) downloadObject.object;
                photoSize = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize());
                // colgram-cg47-dl-photo-gate
                if (photoSize == null) {
                    continue;
                }
                org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
                boolean colgramWifiPh = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
                boolean colgramFgPh = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
                boolean colgramPmOrSmall = colgramIsDownloadPmOrSmall(downloadObject);
                boolean colgramAntiDelPh = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
                long colgramPhSize = photoSize.size > 0 ? photoSize.size : 0L;
                String colgramPhName = FileLoader.getAttachFileName(photoSize);
                colgramAntiDelExempt = org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                        org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO, colgramPhSize, colgramPmOrSmall, downloadObject.secret, colgramAntiDelPh);
                if (colgramAntiDelExempt) {
                    if (colgramIsAntiDeleteMediaSafetyBlocked(colgramPhName, "image/jpeg", colgramPhSize, colgramWifiPh)) {
                        continue;
                    }
                } else {
                    if (colgramBgDiet) {
                        continue;
                    }
                    if (org.colgram.core.ColgramTrafficSaver.canBlockAutoDownload(
                            org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO, colgramPhSize, colgramWifiPh, colgramFgPh, colgramPmOrSmall, downloadObject.secret, colgramAntiDelPh)) {
                        org.colgram.core.ColgramTrafficSaver.recordBlockedOnce(
                                ApplicationLoader.applicationContext, "doc:photo:" + photo.id, colgramPhSize);
                        continue;
                    }
                    if (isColgramAutoDownloadSizeOrPolicyBlocked(colgramPhName, "image/jpeg", colgramPhSize)) {
                        continue;
                    }
                }
                path = FileLoader.getAttachFileName(photoSize);
            } else {
                path = null;
            }
            if (path == null || downloadQueueKeys.containsKey(path)) {
                continue;
            }
            int colgramPriority = colgramAntiDelExempt
                    ? (downloadObject.secret ? FileLoader.PRIORITY_HIGH : FileLoader.PRIORITY_NORMAL)
                    : FileLoader.PRIORITY_LOW;
            boolean added = true;
            if (photoSize != null) {
                TLRPC.Photo photo = (TLRPC.Photo) downloadObject.object;
                int cacheType;
                if (downloadObject.secret) {
                    cacheType = 2;
                } else if (downloadObject.forceCache) {
                    cacheType = 1;
                } else {
                    cacheType = 0;
                }
                getFileLoader().loadFile(ImageLocation.getForPhoto(photoSize, photo), downloadObject.parent, null, colgramPriority, cacheType);
                // colgram-cg48-no-dlq-wedge
                added = getFileLoader().isLoadingFile(path);
            } else if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                getFileLoader().loadFile(document, downloadObject.parent, colgramPriority, downloadObject.secret ? 2 : 0, true);
                added = getFileLoader().isLoadingFile(path);
            } else {
                added = false;
            }""",
        "DownloadController.processDownloadObjects allow Anti-Delete exempt PM/small-chat/TTL media on background LTE & ULTRA at NORMAL/HIGH priority (CG47+CG48)",
        superseded_marker="// colgram-cg47-antidelete-bg-dl-seal",
    )
    _dl_has_no_wedge = False
    if os.path.isfile(dl_ctrl):
        with open(dl_ctrl, "r", encoding="utf-8", errors="ignore") as _dlf:
            _dl_txt = _dlf.read()
            _dl_has_no_wedge = "// colgram-cg47-antidelete-bg-dl-seal" in _dl_txt and "// colgram-cg48-no-dlq-wedge" not in _dl_txt
    if _dl_has_no_wedge:
        _safe_patch_eol_variants(
            eol_patch_fn,
            dl_ctrl,
            [
                """                getFileLoader().loadFile(ImageLocation.getForPhoto(photoSize, photo), downloadObject.parent, null, colgramPriority, cacheType);
            } else if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                getFileLoader().loadFile(document, downloadObject.parent, colgramPriority, downloadObject.secret ? 2 : 0, true);
            } else {
                added = false;
            }""",
            ],
            """                getFileLoader().loadFile(ImageLocation.getForPhoto(photoSize, photo), downloadObject.parent, null, colgramPriority, cacheType);
                // colgram-cg48-no-dlq-wedge
                added = getFileLoader().isLoadingFile(path);
            } else if (downloadObject.object instanceof TLRPC.Document) {
                TLRPC.Document document = (TLRPC.Document) downloadObject.object;
                getFileLoader().loadFile(document, downloadObject.parent, colgramPriority, downloadObject.secret ? 2 : 0, true);
                added = getFileLoader().isLoadingFile(path);
            } else {
                added = false;
            }""",
            "DownloadController.processDownloadObjects skip queue insertion when FileLoader drops early (CG48)",
            superseded_marker="// colgram-cg48-no-dlq-wedge",
        )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """    protected void newDownloadObjectsAvailable(int downloadMask) {
        if (isColgramBackgroundMeteredDietActive()) {
            return;
        }
        int mask = getCurrentDownloadMask();""",
        ],
        """    protected void newDownloadObjectsAvailable(int downloadMask) {
        // colgram-cg47-newdl-antidelete-bg
        boolean colgramBgDiet = isColgramBackgroundMeteredDietActive();
        boolean colgramAntiDelBg = colgramBgDiet && colgramIsAntiDeleteMediaPreserveEnabled();
        if (colgramBgDiet && !colgramAntiDelBg) {
            return;
        }
        int mask = getCurrentDownloadMask();
        if (colgramAntiDelBg && mask == 0) {
            mask = AUTODOWNLOAD_TYPE_PHOTO | AUTODOWNLOAD_TYPE_AUDIO | AUTODOWNLOAD_TYPE_VIDEO;
        }""",
        "DownloadController.newDownloadObjectsAvailable wake background queue for Anti-Delete exempt PM/small-chat/TTL media (CG47)",
        superseded_marker="// colgram-cg47-newdl-antidelete-bg",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """            if (state == 0 || state == 2) {
                getMessagesStorage().removeFromDownloadQueue(downloadObject.id, downloadObject.type, false /*state != 0*/);
            }""",
        ],
        """            if (state == 0 || state == 2) {
                getMessagesStorage().removeFromDownloadQueue(downloadObject.id, downloadObject.type, false /*state != 0*/);
            }
            // colgram-cg47-autopin-dl-finished
            // colgram-cg48-dedupe-dl-autopin
            Object colgramPinParent = downloadObject.parent;
            if (state == 0 && colgramIsAntiDeleteMediaPreserveEnabled()
                    && !(colgramPinParent instanceof MessageObject)
                    && (colgramIsDownloadPmOrSmall(downloadObject) || downloadObject.secret)) {
                final long colgramPinDid = colgramParseDownloadDialogId(downloadObject.parent);
                final int colgramPinMid = colgramParseDownloadMessageId(downloadObject.parent);
                if (colgramPinDid != 0L && colgramPinMid > 0) {
                    final boolean colgramUseCache = downloadObject.secret || downloadObject.forceCache;
                    final Object colgramDlObj = downloadObject.object;
                    final int colgramPhotoSz = AndroidUtilities.getPhotoSize();
                    Utilities.globalQueue.postRunnable(() -> {
                        try {
                            java.io.File colgramPinFile = null;
                            if (colgramDlObj instanceof TLRPC.Document) {
                                colgramPinFile = getFileLoader().getPathToAttach((TLRPC.Document) colgramDlObj, colgramUseCache);
                            } else if (colgramDlObj instanceof TLRPC.Photo) {
                                TLRPC.PhotoSize colgramPs = FileLoader.getClosestPhotoSizeWithSize(((TLRPC.Photo) colgramDlObj).sizes, colgramPhotoSz);
                                if (colgramPs != null) {
                                    colgramPinFile = getFileLoader().getPathToAttach(colgramPs, colgramUseCache);
                                }
                            }
                            if (colgramPinFile != null && colgramPinFile.isFile()) {
                                long colgramPinLen = colgramPinFile.length();
                                int colgramMaxMb = org.colgram.core.ColgramConfig.getAntiDeleteMaxMediaMb();
                                if (colgramPinLen > 0L
                                        && (colgramMaxMb <= 0 || colgramPinLen <= colgramMaxMb * 1024L * 1024L)
                                        && !org.colgram.core.ColgramInfiniteStorage.isAntiDeletePinned(colgramPinFile)) {
                                    org.colgram.core.ColgramInfiniteStorage.pinAntiDeleteMedia(
                                            ApplicationLoader.applicationContext, currentAccount, colgramPinDid, colgramPinMid, colgramPinFile);
                                }
                            }
                        } catch (Throwable ignored) {}
                    });
                }
            }""",
        "DownloadController.checkDownloadFinished auto-pin completed background Anti-Delete PM/small-chat/TTL media without double-pinning (CG47+CG48)",
        superseded_marker="// colgram-cg47-autopin-dl-finished",
    )
    _dl_needs_pin_dedupe = False
    if os.path.isfile(dl_ctrl):
        with open(dl_ctrl, "r", encoding="utf-8", errors="ignore") as _dlf:
            _dl_txt = _dlf.read()
            _dl_needs_pin_dedupe = "// colgram-cg47-autopin-dl-finished" in _dl_txt and "// colgram-cg48-dedupe-dl-autopin" not in _dl_txt
    if _dl_needs_pin_dedupe:
        _safe_patch_eol_variants(
            eol_patch_fn,
            dl_ctrl,
            [
                """            // colgram-cg47-autopin-dl-finished
            if (state == 0 && colgramIsAntiDeleteMediaPreserveEnabled()
                    && (colgramIsDownloadPmOrSmall(downloadObject) || downloadObject.secret)) {
                final long colgramPinDid = colgramParseDownloadDialogId(downloadObject.parent);
                final int colgramPinMid = colgramParseDownloadMessageId(downloadObject.parent);
                if (colgramPinDid != 0L && colgramPinMid > 0) {
                    final boolean colgramUseCache = downloadObject.secret || downloadObject.forceCache;
                    final Object colgramDlObj = downloadObject.object;
                    final int colgramPhotoSz = AndroidUtilities.getPhotoSize();
                    Utilities.globalQueue.postRunnable(() -> {
                        try {
                            java.io.File colgramPinFile = null;
                            if (colgramDlObj instanceof TLRPC.Document) {
                                colgramPinFile = getFileLoader().getPathToAttach((TLRPC.Document) colgramDlObj, colgramUseCache);
                            } else if (colgramDlObj instanceof TLRPC.Photo) {
                                TLRPC.PhotoSize colgramPs = FileLoader.getClosestPhotoSizeWithSize(((TLRPC.Photo) colgramDlObj).sizes, colgramPhotoSz);
                                if (colgramPs != null) {
                                    colgramPinFile = getFileLoader().getPathToAttach(colgramPs, colgramUseCache);
                                }
                            }
                            if (colgramPinFile != null && colgramPinFile.isFile()) {
                                long colgramPinLen = colgramPinFile.length();
                                int colgramMaxMb = org.colgram.core.ColgramConfig.getAntiDeleteMaxMediaMb();
                                if (colgramPinLen > 0L && (colgramMaxMb <= 0 || colgramPinLen <= colgramMaxMb * 1024L * 1024L)) {
                                    org.colgram.core.ColgramInfiniteStorage.pinAntiDeleteMedia(
                                            ApplicationLoader.applicationContext, colgramPinDid, colgramPinMid, colgramPinFile);
                                }
                            }
                        } catch (Throwable ignored) {}
                    });
                }
            }""",
                """            // colgram-cg47-autopin-dl-finished
            if (state == 0 && colgramIsAntiDeleteMediaPreserveEnabled()
                    && (colgramIsDownloadPmOrSmall(downloadObject) || downloadObject.secret)) {
                final long colgramPinDid = colgramParseDownloadDialogId(downloadObject.parent);
                final int colgramPinMid = colgramParseDownloadMessageId(downloadObject.parent);
                if (colgramPinDid != 0L && colgramPinMid > 0) {
                    final boolean colgramUseCache = downloadObject.secret || downloadObject.forceCache;
                    final Object colgramDlObj = downloadObject.object;
                    final int colgramPhotoSz = AndroidUtilities.getPhotoSize();
                    Utilities.globalQueue.postRunnable(() -> {
                        try {
                            java.io.File colgramPinFile = null;
                            if (colgramDlObj instanceof TLRPC.Document) {
                                colgramPinFile = getFileLoader().getPathToAttach((TLRPC.Document) colgramDlObj, colgramUseCache);
                            } else if (colgramDlObj instanceof TLRPC.Photo) {
                                TLRPC.PhotoSize colgramPs = FileLoader.getClosestPhotoSizeWithSize(((TLRPC.Photo) colgramDlObj).sizes, colgramPhotoSz);
                                if (colgramPs != null) {
                                    colgramPinFile = getFileLoader().getPathToAttach(colgramPs, colgramUseCache);
                                }
                            }
                            if (colgramPinFile != null && colgramPinFile.isFile()) {
                                long colgramPinLen = colgramPinFile.length();
                                if (colgramPinLen > 0L && colgramPinLen <= org.colgram.core.ColgramTrafficSaver.ANTI_DELETE_MAX_VIDEO_BYTES) {
                                    org.colgram.core.ColgramInfiniteStorage.pinAntiDeleteMedia(
                                            ApplicationLoader.applicationContext, colgramPinDid, colgramPinMid, colgramPinFile);
                                }
                            }
                        } catch (Throwable ignored) {}
                    });
                }
            }""",
            ],
            """            // colgram-cg47-autopin-dl-finished
            // colgram-cg48-dedupe-dl-autopin
            Object colgramPinParent = downloadObject.parent;
            if (state == 0 && colgramIsAntiDeleteMediaPreserveEnabled()
                    && !(colgramPinParent instanceof MessageObject)
                    && (colgramIsDownloadPmOrSmall(downloadObject) || downloadObject.secret)) {
                final long colgramPinDid = colgramParseDownloadDialogId(downloadObject.parent);
                final int colgramPinMid = colgramParseDownloadMessageId(downloadObject.parent);
                if (colgramPinDid != 0L && colgramPinMid > 0) {
                    final boolean colgramUseCache = downloadObject.secret || downloadObject.forceCache;
                    final Object colgramDlObj = downloadObject.object;
                    final int colgramPhotoSz = AndroidUtilities.getPhotoSize();
                    Utilities.globalQueue.postRunnable(() -> {
                        try {
                            java.io.File colgramPinFile = null;
                            if (colgramDlObj instanceof TLRPC.Document) {
                                colgramPinFile = getFileLoader().getPathToAttach((TLRPC.Document) colgramDlObj, colgramUseCache);
                            } else if (colgramDlObj instanceof TLRPC.Photo) {
                                TLRPC.PhotoSize colgramPs = FileLoader.getClosestPhotoSizeWithSize(((TLRPC.Photo) colgramDlObj).sizes, colgramPhotoSz);
                                if (colgramPs != null) {
                                    colgramPinFile = getFileLoader().getPathToAttach(colgramPs, colgramUseCache);
                                }
                            }
                            if (colgramPinFile != null && colgramPinFile.isFile()) {
                                long colgramPinLen = colgramPinFile.length();
                                int colgramMaxMb = org.colgram.core.ColgramConfig.getAntiDeleteMaxMediaMb();
                                if (colgramPinLen > 0L
                                        && (colgramMaxMb <= 0 || colgramPinLen <= colgramMaxMb * 1024L * 1024L)
                                        && !org.colgram.core.ColgramInfiniteStorage.isAntiDeletePinned(colgramPinFile)) {
                                    org.colgram.core.ColgramInfiniteStorage.pinAntiDeleteMedia(
                                            ApplicationLoader.applicationContext, currentAccount, colgramPinDid, colgramPinMid, colgramPinFile);
                                }
                            }
                        } catch (Throwable ignored) {}
                    });
                }
            }""",
            "DownloadController.checkDownloadFinished deduplicate auto-pin against FileLoader (CG48)",
            superseded_marker="// colgram-cg48-dedupe-dl-autopin",
        )
    if os.path.isfile(dl_ctrl):
        with open(dl_ctrl, "r", encoding="utf-8", errors="ignore") as _dlf2:
            _dl_txt2 = _dlf2.read()
        if "&& !(downloadObject.parent instanceof MessageObject)" in _dl_txt2:
            _safe_patch_eol_variants(
                eol_patch_fn,
                dl_ctrl,
                [
                    """            // colgram-cg47-autopin-dl-finished
            // colgram-cg48-dedupe-dl-autopin
            if (state == 0 && colgramIsAntiDeleteMediaPreserveEnabled()
                    && !(downloadObject.parent instanceof MessageObject)
                    && (colgramIsDownloadPmOrSmall(downloadObject) || downloadObject.secret)) {"""
                ],
                """            // colgram-cg47-autopin-dl-finished
            // colgram-cg48-dedupe-dl-autopin
            Object colgramPinParent = downloadObject.parent;
            if (state == 0 && colgramIsAntiDeleteMediaPreserveEnabled()
                    && !(colgramPinParent instanceof MessageObject)
                    && (colgramIsDownloadPmOrSmall(downloadObject) || downloadObject.secret)) {""",
                "DownloadController.checkDownloadFinished widen downloadObject.parent to Object for javac (CG48)",
                superseded_marker="Object colgramPinParent = downloadObject.parent;",
            )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """    // colgram-cg47-antidelete-seal-helpers
    private static boolean colgramIsAntiDeleteMediaPreserveEnabled() {""",
        ],
        """    // colgram-cg47-antidelete-seal-helpers
    public void colgramTriggerAntiDeleteDownloads(int downloadMask) {
        newDownloadObjectsAvailable(downloadMask);
    }

    private static boolean colgramIsAntiDeleteMediaPreserveEnabled() {""",
        "DownloadController expose public colgramTriggerAntiDeleteDownloads helper (CG47)",
        superseded_marker="public void colgramTriggerAntiDeleteDownloads(",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """        if (downloadObject.parent instanceof TLRPC.Message) {
            TLRPC.Peer peer = ((TLRPC.Message) downloadObject.parent).peer_id;
            return peer instanceof TLRPC.TL_peerUser || peer instanceof TLRPC.TL_peerChat;
        }
        if (downloadObject.parent instanceof MessageObject) {
            MessageObject mo = (MessageObject) downloadObject.parent;
            return mo.getDialogId() > 0L
                    || (mo.messageOwner != null && mo.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
        }
        if (downloadObject.parent instanceof String) {
            String s = (String) downloadObject.parent;""",
        ],
        """        Object colgramParent = downloadObject.parent;
        if (colgramParent instanceof TLRPC.Message) {
            TLRPC.Peer peer = ((TLRPC.Message) colgramParent).peer_id;
            return peer instanceof TLRPC.TL_peerUser || peer instanceof TLRPC.TL_peerChat;
        }
        if (colgramParent instanceof MessageObject) {
            MessageObject mo = (MessageObject) colgramParent;
            return mo.getDialogId() > 0L
                    || (mo.messageOwner != null && mo.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
        }
        if (colgramParent instanceof String) {
            String s = (String) colgramParent;""",
        "DownloadController.colgramIsDownloadPmOrSmall widen downloadObject.parent to Object (CG47)",
        superseded_marker="Object colgramParent = downloadObject.parent;",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        dl_ctrl,
        [
            """                            if (colgramDlObj instanceof TLRPC.Document) {
                                colgramPinFile = getFileLoader().getPathToAttach(colgramDlObj, colgramUseCache);""",
        ],
        """                            if (colgramDlObj instanceof TLRPC.Document) {
                                colgramPinFile = getFileLoader().getPathToAttach((TLRPC.Document) colgramDlObj, colgramUseCache);""",
        "DownloadController.checkDownloadFinished cast colgramDlObj to TLRPC.Document (CG47)",
        superseded_marker="getPathToAttach((TLRPC.Document) colgramDlObj, colgramUseCache)",
    )

    # 4. FileLoader.java: wire ColgramTrafficSaver helper into loadFileInternal/loadFile + use isDuplicateRecentTransferIfOnDisk.
    file_loader = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "FileLoader.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            """    private boolean isColgramAutoDownloadBlocked(TLRPC.Document document) {
        if (document == null) {
            return false;
        }
        org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        return org.colgram.core.ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                getDocumentFileName(document), document.mime_type, document.size, isWifi, capBytes);
    }""",
        ],
        """    private boolean isColgramAutoDownloadBlocked(TLRPC.Document document) {
        if (document == null) {
            return false;
        }
        org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        return org.colgram.core.ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                getDocumentFileName(document), document.mime_type, document.size, isWifi, capBytes);
    }

    // colgram-cg44-fileloader-trafficsaver
    private boolean isColgramTrafficBlocked(TLRPC.Document document, Object parentObject) {
        if (document == null) {
            return false;
        }
        org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        boolean fg = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
        boolean pmOrSmall = false;
        boolean ttl = false;
        int mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
        if (parentObject instanceof MessageObject) {
            MessageObject mo = (MessageObject) parentObject;
            long did = mo.getDialogId();
            pmOrSmall = did > 0L || (mo.messageOwner != null && mo.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
            ttl = mo.messageOwner != null && (mo.messageOwner.ttl > 0 || (mo.messageOwner.media != null && mo.messageOwner.media.ttl_seconds > 0));
            if (mo.isVoice()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
            } else if (mo.isRoundVideo()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
            } else if (mo.isGif()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
            } else if (mo.isAnimatedSticker() || mo.isVideoSticker()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
            } else if (mo.isVideo()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
            } else if (mo.isPhoto()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO;
            }
        } else if (document.mime_type != null && document.mime_type.startsWith("video/")) {
            mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
        }
        return org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(
                mediaType, document.size, isWifi, fg, pmOrSmall, ttl, org.colgram.core.ColgramConfig.isAntiDeleteEnabled());
    }""",
        "FileLoader.java add isColgramTrafficBlocked helper with Anti-Delete PM/small-chat/TTL exemption (CG44)",
        superseded_marker="// colgram-cg44-fileloader-trafficsaver",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            """        if (isAutoDownload && isColgramAutoDownloadBlocked(document)) {
            loadOperationPathsUI.remove(fileName);
            return null;
        }""",
        ],
        """        if (isAutoDownload && isColgramAutoDownloadBlocked(document)) {
            loadOperationPathsUI.remove(fileName);
            return null;
        }
        if (isAutoDownload && isColgramTrafficBlocked(document, parentObject)) { // colgram-cg44-fl-int-traffic
            loadOperationPathsUI.remove(fileName);
            return null;
        }""",
        "FileLoader.loadFileInternal enforce isColgramTrafficBlocked for auto-downloads (CG44)",
        superseded_marker="// colgram-cg44-fl-int-traffic",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            """    private void loadFile(final TLRPC.Document document, final SecureDocument secureDocument, final WebFile webDocument, TLRPC.TL_fileLocationToBeDeprecated location, final ImageLocation imageLocation, final Object parentObject, final String locationExt, final long locationSize, final int priority, final int cacheType, final boolean isAutoDownload) {
        if (isAutoDownload && isColgramAutoDownloadBlocked(document)) {
            return;
        }""",
        ],
        """    private void loadFile(final TLRPC.Document document, final SecureDocument secureDocument, final WebFile webDocument, TLRPC.TL_fileLocationToBeDeprecated location, final ImageLocation imageLocation, final Object parentObject, final String locationExt, final long locationSize, final int priority, final int cacheType, final boolean isAutoDownload) {
        if (isAutoDownload && isColgramAutoDownloadBlocked(document)) {
            return;
        }
        if (isAutoDownload && isColgramTrafficBlocked(document, parentObject)) { // colgram-cg44-fl-ext-traffic
            return;
        }""",
        "FileLoader.loadFile enforce isColgramTrafficBlocked for auto-downloads (CG44)",
        superseded_marker="// colgram-cg44-fl-ext-traffic",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            """            boolean colgramOnDisk = colgramExisting != null && colgramExisting.isFile() && colgramExisting.length() > 0L;
            if (colgramOnDisk && org.colgram.core.ColgramTrafficSaver.isDuplicateRecentTransfer(
                    fileName, colgramExpectedBytes, System.currentTimeMillis())) {
                return;
            }""",
        ],
        """            boolean colgramOnDisk = colgramExisting != null && colgramExisting.isFile() && colgramExisting.length() > 0L;
            // colgram-cg44-dup-if-on-disk
            if (org.colgram.core.ColgramTrafficSaver.isDuplicateRecentTransferIfOnDisk(
                    fileName, colgramExpectedBytes, System.currentTimeMillis(), colgramOnDisk)) {
                return;
            }""",
        "FileLoader.loadFile delegate duplicate transfer skip to ColgramTrafficSaver.isDuplicateRecentTransferIfOnDisk (CG44)",
        superseded_marker="// colgram-cg44-dup-if-on-disk",
    )
    # CG47 Anti-Delete Seal in FileLoader: parse DownloadController "sent_0_<mid>_<did>_..." parent strings,
    # treat cacheType == 2 (encrypted/TTL/view-once) as TTL, and allow Anti-Delete exempt media up to 20 MB
    # while keeping dangerous extensions & > 20 MB strictly blocked.
    _safe_patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            """    // colgram-cg44-fileloader-trafficsaver
    private boolean isColgramTrafficBlocked(TLRPC.Document document, Object parentObject) {
        if (document == null) {
            return false;
        }
        org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        boolean fg = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
        boolean pmOrSmall = false;
        boolean ttl = false;
        int mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
        if (parentObject instanceof MessageObject) {
            MessageObject mo = (MessageObject) parentObject;
            long did = mo.getDialogId();
            pmOrSmall = did > 0L || (mo.messageOwner != null && mo.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
            ttl = mo.messageOwner != null && (mo.messageOwner.ttl > 0 || (mo.messageOwner.media != null && mo.messageOwner.media.ttl_seconds > 0));
            if (mo.isVoice()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
            } else if (mo.isRoundVideo()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
            } else if (mo.isGif()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
            } else if (mo.isAnimatedSticker() || mo.isVideoSticker()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
            } else if (mo.isVideo()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
            } else if (mo.isPhoto()) {
                mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO;
            }
        } else if (document.mime_type != null && document.mime_type.startsWith("video/")) {
            mediaType = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
        }
        return org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(
                mediaType, document.size, isWifi, fg, pmOrSmall, ttl, org.colgram.core.ColgramConfig.isAntiDeleteEnabled());
    }""",
        ],
        """    // colgram-cg44-fileloader-trafficsaver
    // colgram-cg47-fl-antidelete-parent-seal
    private boolean isColgramTrafficBlocked(TLRPC.Document document, Object parentObject) {
        return isColgramTrafficBlocked(document, parentObject, 0);
    }

    private int colgramClassifyDocMediaType(TLRPC.Document document, Object parentObject) {
        if (parentObject instanceof MessageObject) {
            MessageObject mo = (MessageObject) parentObject;
            if (mo.isVoice()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
            } else if (mo.isRoundVideo()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
            } else if (mo.isGif()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
            } else if (mo.isAnimatedSticker() || mo.isVideoSticker() || mo.isSticker()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
            } else if (mo.isVideo()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
            } else if (mo.isPhoto()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO;
            }
            return org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
        }
        if (document != null) {
            if (MessageObject.isVoiceDocument(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
            } else if (MessageObject.isRoundVideoDocument(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
            } else if (MessageObject.isGifDocument(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
            } else if (MessageObject.isAnimatedStickerDocument(document, true)
                    || MessageObject.isVideoStickerDocument(document)
                    || MessageObject.isStickerDocument(document)
                    || colgramIsCustomEmojiDoc(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
            } else if (MessageObject.isVideoDocument(document)
                    || (document.mime_type != null && document.mime_type.startsWith("video/"))) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
            }
        }
        return org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
    }

    // colgram-cg62-custom-emoji-classifier
    private static boolean colgramIsCustomEmojiDoc(TLRPC.Document document) {
        if (document == null || document.attributes == null) {
            return false;
        }
        for (int i = 0, n = document.attributes.size(); i < n; i++) {
            if (document.attributes.get(i) instanceof TLRPC.TL_documentAttributeCustomEmoji) {
                return true;
            }
        }
        return false;
    }

    private boolean isColgramAntiDeleteDocExempt(TLRPC.Document document, Object parentObject, int cacheType) {
        if (document == null || !org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {
            return false;
        }
        org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
        boolean pmOrSmall = false;
        boolean ttl = cacheType == ImageLoader.CACHE_TYPE_ENCRYPTED;
        if (parentObject instanceof MessageObject) {
            MessageObject mo = (MessageObject) parentObject;
            long did = mo.getDialogId();
            pmOrSmall = did > 0L || (mo.messageOwner != null && mo.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
            ttl = ttl || (mo.messageOwner != null && (mo.messageOwner.ttl > 0 || (mo.messageOwner.media != null && mo.messageOwner.media.ttl_seconds > 0)));
        } else if (parentObject instanceof TLRPC.Message) {
            TLRPC.Message msg = (TLRPC.Message) parentObject;
            pmOrSmall = msg.peer_id instanceof TLRPC.TL_peerUser || msg.peer_id instanceof TLRPC.TL_peerChat;
            ttl = ttl || msg.ttl > 0 || (msg.media != null && msg.media.ttl_seconds > 0);
        } else if (parentObject instanceof String) {
            String s = (String) parentObject;
            if (s.startsWith("sent_")) {
                String[] parts = s.split("_");
                pmOrSmall = parts.length >= 4 && "0".equals(parts[1]) && !"0".equals(parts[3]);
            }
        }
        return org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                colgramClassifyDocMediaType(document, parentObject), document.size, pmOrSmall, ttl, true);
    }

    private boolean isColgramAutoDownloadBlocked(TLRPC.Document document, Object parentObject, int cacheType) {
        if (document == null) {
            return false;
        }
        if (isColgramAntiDeleteDocExempt(document, parentObject, cacheType)) {
            org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);
            boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
            long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                    ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
            return org.colgram.core.ColgramFileSafetyPolicy.assess(
                    getDocumentFileName(document), document.mime_type, document.size, isWifi, 20, 20, capBytes,
                    org.colgram.core.ColgramShieldConfig.isMalwareDownloadShieldEnabled()).autoDownloadBlocked;
        }
        return isColgramAutoDownloadBlocked(document);
    }

    private boolean isColgramTrafficBlocked(TLRPC.Document document, Object parentObject, int cacheType) {
        if (document == null) {
            return false;
        }
        org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        boolean fg = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
        boolean pmOrSmall = false;
        boolean ttl = cacheType == ImageLoader.CACHE_TYPE_ENCRYPTED;
        if (parentObject instanceof MessageObject) {
            MessageObject mo = (MessageObject) parentObject;
            long did = mo.getDialogId();
            pmOrSmall = did > 0L || (mo.messageOwner != null && mo.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
            ttl = ttl || (mo.messageOwner != null && (mo.messageOwner.ttl > 0 || (mo.messageOwner.media != null && mo.messageOwner.media.ttl_seconds > 0)));
        } else if (parentObject instanceof TLRPC.Message) {
            TLRPC.Message msg = (TLRPC.Message) parentObject;
            pmOrSmall = msg.peer_id instanceof TLRPC.TL_peerUser || msg.peer_id instanceof TLRPC.TL_peerChat;
            ttl = ttl || msg.ttl > 0 || (msg.media != null && msg.media.ttl_seconds > 0);
        } else if (parentObject instanceof String) {
            String s = (String) parentObject;
            if (s.startsWith("sent_")) {
                String[] parts = s.split("_");
                pmOrSmall = parts.length >= 4 && "0".equals(parts[1]) && !"0".equals(parts[3]);
            }
        }
        int mediaType = colgramClassifyDocMediaType(document, parentObject);
        return org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(
                mediaType, document.size, isWifi, fg, pmOrSmall, ttl, org.colgram.core.ColgramConfig.isAntiDeleteEnabled());
    }""",
        "FileLoader.java parse sent_0 parent strings, cacheType==2 TTL, and 20 MB Anti-Delete safety cap (CG47)",
        superseded_marker="// colgram-cg47-fl-antidelete-parent-seal",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            """            } else if (mo.isAnimatedSticker() || mo.isVideoSticker()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
            } else if (mo.isVideo()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
            } else if (mo.isPhoto()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO;
            }
            return org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
        }
        if (document != null) {
            if (MessageObject.isVoiceDocument(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
            } else if (MessageObject.isRoundVideoDocument(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
            } else if (MessageObject.isGifDocument(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
            } else if (MessageObject.isAnimatedStickerDocument(document, true)
                    || MessageObject.isVideoStickerDocument(document)
                    || MessageObject.isStickerDocument(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
            } else if (MessageObject.isVideoDocument(document)
                    || (document.mime_type != null && document.mime_type.startsWith("video/"))) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
            }
        }
        return org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
    }""",
        ],
        """            } else if (mo.isAnimatedSticker() || mo.isVideoSticker() || mo.isSticker()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
            } else if (mo.isVideo()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
            } else if (mo.isPhoto()) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO;
            }
            return org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
        }
        if (document != null) {
            if (MessageObject.isVoiceDocument(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
            } else if (MessageObject.isRoundVideoDocument(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
            } else if (MessageObject.isGifDocument(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
            } else if (MessageObject.isAnimatedStickerDocument(document, true)
                    || MessageObject.isVideoStickerDocument(document)
                    || MessageObject.isStickerDocument(document)
                    || colgramIsCustomEmojiDoc(document)) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
            } else if (MessageObject.isVideoDocument(document)
                    || (document.mime_type != null && document.mime_type.startsWith("video/"))) {
                return org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
            }
        }
        return org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
    }

    // colgram-cg62-custom-emoji-classifier
    private static boolean colgramIsCustomEmojiDoc(TLRPC.Document document) {
        if (document == null || document.attributes == null) {
            return false;
        }
        for (int i = 0, n = document.attributes.size(); i < n; i++) {
            if (document.attributes.get(i) instanceof TLRPC.TL_documentAttributeCustomEmoji) {
                return true;
            }
        }
        return false;
    }""",
        "FileLoader.java classify static stickers and TG Premium custom emoji as MEDIA_STICKER (CG62)",
        superseded_marker="// colgram-cg62-custom-emoji-classifier",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            """        if (isAutoDownload && isColgramAutoDownloadBlocked(document)) {
            loadOperationPathsUI.remove(fileName);
            return null;
        }
        if (isAutoDownload && isColgramTrafficBlocked(document, parentObject)) { // colgram-cg44-fl-int-traffic
            loadOperationPathsUI.remove(fileName);
            return null;
        }""",
        ],
        """        if (isAutoDownload && isColgramAutoDownloadBlocked(document, parentObject, cacheType)) { // colgram-cg47-fl-int-seal
            loadOperationPathsUI.remove(fileName);
            return null;
        }
        if (isAutoDownload && isColgramTrafficBlocked(document, parentObject, cacheType)) { // colgram-cg44-fl-int-traffic
            loadOperationPathsUI.remove(fileName);
            return null;
        }""",
        "FileLoader.loadFileInternal pass parentObject and cacheType to Anti-Delete safety/traffic gates (CG47)",
        superseded_marker="// colgram-cg47-fl-int-seal",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        file_loader,
        [
            """    private void loadFile(final TLRPC.Document document, final SecureDocument secureDocument, final WebFile webDocument, TLRPC.TL_fileLocationToBeDeprecated location, final ImageLocation imageLocation, final Object parentObject, final String locationExt, final long locationSize, final int priority, final int cacheType, final boolean isAutoDownload) {
        if (isAutoDownload && isColgramAutoDownloadBlocked(document)) {
            return;
        }
        if (isAutoDownload && isColgramTrafficBlocked(document, parentObject)) { // colgram-cg44-fl-ext-traffic
            return;
        }""",
        ],
        """    private void loadFile(final TLRPC.Document document, final SecureDocument secureDocument, final WebFile webDocument, TLRPC.TL_fileLocationToBeDeprecated location, final ImageLocation imageLocation, final Object parentObject, final String locationExt, final long locationSize, final int priority, final int cacheType, final boolean isAutoDownload) {
        if (isAutoDownload && isColgramAutoDownloadBlocked(document, parentObject, cacheType)) { // colgram-cg47-fl-ext-seal
            return;
        }
        if (isAutoDownload && isColgramTrafficBlocked(document, parentObject, cacheType)) { // colgram-cg44-fl-ext-traffic
            return;
        }""",
        "FileLoader.loadFile pass parentObject and cacheType to Anti-Delete safety/traffic gates (CG47)",
        superseded_marker="// colgram-cg47-fl-ext-seal",
    )

    # 5. LiteMode.java: cellular Smart/Ultra Saver video/GIF suppression & ColgramOptimizer Cool-Lock UI motion.
    lite_mode = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "LiteMode.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        lite_mode,
        [
            """            if (lastPowerSaverApplied) {
                onPowerSaverApplied(lastPowerSaverApplied = false);
            }
        }
        // colgram-cg44-litemode-adaptive
        if (!ignorePowerSaving) {
            android.content.Context colgramLiteCtx = ApplicationLoader.applicationContext;
            // colgram-cg50-litemode-snapshot
            if (colgramLiteCtx != null && !org.colgram.core.ColgramOptimizer.snapshotMotionState(colgramLiteCtx)) {
                return value & ~(FLAG_CHAT_BLUR | FLAG_PARTICLES | FLAG_LIQUID_GLASS
                        | FLAG_CHAT_SCALE | FLAG_CHAT_THANOS | FLAG_AUTOPLAY_VIDEOS
                        | FLAG_AUTOPLAY_GIFS | FLAG_CHAT_BACKGROUND);
            }
            if (!ApplicationLoader.isConnectedToWiFi() && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(colgramLiteCtx)) {
                int colgramCellMask = org.colgram.core.ColgramTrafficSaver.isStrictDataSaverActive(colgramLiteCtx)
                        ? (FLAG_AUTOPLAY_VIDEOS | FLAG_AUTOPLAY_GIFS)
                        : FLAG_AUTOPLAY_VIDEOS;
                return value & ~colgramCellMask;
            }
        }
        return value;""",
            """            if (lastPowerSaverApplied) {
                onPowerSaverApplied(lastPowerSaverApplied = false);
            }
        }
        // colgram-cg44-litemode-adaptive
        if (!ignorePowerSaving) {
            android.content.Context colgramLiteCtx = ApplicationLoader.applicationContext;
            if (colgramLiteCtx != null && org.colgram.core.ColgramOptimizer.shouldUseLowPowerUiMotion(colgramLiteCtx)) {
                return value & ~(FLAG_CHAT_BLUR | FLAG_PARTICLES | FLAG_LIQUID_GLASS
                        | FLAG_CHAT_SCALE | FLAG_CHAT_THANOS | FLAG_AUTOPLAY_VIDEOS
                        | FLAG_AUTOPLAY_GIFS | FLAG_CHAT_BACKGROUND);
            }
            if (!ApplicationLoader.isConnectedToWiFi() && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(colgramLiteCtx)) {
                int colgramCellMask = org.colgram.core.ColgramTrafficSaver.isStrictDataSaverActive(colgramLiteCtx)
                        ? (FLAG_AUTOPLAY_VIDEOS | FLAG_AUTOPLAY_GIFS)
                        : FLAG_AUTOPLAY_VIDEOS;
                return value & ~colgramCellMask;
            }
        }
        return value;""",
            """            if (lastPowerSaverApplied) {
                onPowerSaverApplied(lastPowerSaverApplied = false);
            }
        }
        // colgram-cg44-litemode-adaptive
        // colgram-cg61-litemode-cool-lock
        if (!ignorePowerSaving) {
            android.content.Context colgramLiteCtx = ApplicationLoader.applicationContext;
            // colgram-cg50-litemode-snapshot
            if (colgramLiteCtx != null && !org.colgram.core.ColgramOptimizer.snapshotMotionState(colgramLiteCtx)) {
                return value & ~(FLAG_CHAT_BLUR | FLAG_PARTICLES | FLAG_LIQUID_GLASS
                        | FLAG_CHAT_SCALE | FLAG_CHAT_THANOS | FLAG_AUTOPLAY_VIDEOS
                        | FLAG_AUTOPLAY_GIFS | FLAG_CHAT_BACKGROUND
                        | FLAG_ANIMATED_EMOJI_CHAT | FLAG_ANIMATED_STICKERS_CHAT
                        | FLAG_ANIMATED_EMOJI_REACTIONS);
            }
            if (!ApplicationLoader.isConnectedToWiFi() && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(colgramLiteCtx)) {
                int colgramCellMask = org.colgram.core.ColgramTrafficSaver.isStrictDataSaverActive(colgramLiteCtx)
                        ? (FLAG_AUTOPLAY_VIDEOS | FLAG_AUTOPLAY_GIFS)
                        : FLAG_AUTOPLAY_VIDEOS;
                return value & ~colgramCellMask;
            }
        }
        return value;""",
            """            if (lastPowerSaverApplied) {
                onPowerSaverApplied(lastPowerSaverApplied = false);
            }
        }
        return value;""",
        ],
        """            if (lastPowerSaverApplied) {
                onPowerSaverApplied(lastPowerSaverApplied = false);
            }
        }
        // colgram-cg44-litemode-adaptive
        // colgram-cg61-litemode-cool-lock
        // colgram-cg62-keep-chat-stickers-emoji
        if (!ignorePowerSaving) {
            android.content.Context colgramLiteCtx = ApplicationLoader.applicationContext;
            // colgram-cg50-litemode-snapshot
            if (colgramLiteCtx != null && !org.colgram.core.ColgramOptimizer.snapshotMotionState(colgramLiteCtx)) {
                return value & ~(FLAG_CHAT_BLUR | FLAG_PARTICLES | FLAG_LIQUID_GLASS
                        | FLAG_CHAT_SCALE | FLAG_CHAT_THANOS | FLAG_AUTOPLAY_VIDEOS
                        | FLAG_AUTOPLAY_GIFS | FLAG_CHAT_BACKGROUND);
            }
            if (!ApplicationLoader.isConnectedToWiFi() && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(colgramLiteCtx)) {
                int colgramCellMask = org.colgram.core.ColgramTrafficSaver.isStrictDataSaverActive(colgramLiteCtx)
                        ? (FLAG_AUTOPLAY_VIDEOS | FLAG_AUTOPLAY_GIFS)
                        : FLAG_AUTOPLAY_VIDEOS;
                return value & ~colgramCellMask;
            }
        }
        return value;""",
        "LiteMode.java suppress decorative motion under Cool-Lock while keeping DM stickers, TG Premium emoji & reactions live (CG44+CG61+CG62)",
        superseded_marker="// colgram-cg62-keep-chat-stickers-emoji",
    )

    # 6. ApplicationLoader.java: defer 4h OTA check to 24h on metered cellular unless charging, skip while thermal-throttled.
    app_loader = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "ApplicationLoader.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """            // Colgram: throttled background OTA update check (every 4 hours when auto-update is enabled)
            try {
                long nowMs = System.currentTimeMillis();
                if (nowMs - org.colgram.core.ColgramConfig.getLastAutoUpdateCheckMs() > 4L * 60L * 60L * 1000L) {""",
        ],
        """            // Colgram: throttled background OTA update check (every 4h Wi-Fi/charging, 24h metered LTE, deferred while hot)
            try {
                // colgram-cg44-ota-cellular-thermal-defer
                long nowMs = System.currentTimeMillis();
                boolean colgramOtaWifiOrCharging = ApplicationLoader.isConnectedToWiFi()
                        || org.colgram.core.ColgramPowerGuard.isCharging(ApplicationLoader.applicationContext);
                long colgramOtaIntervalMs = colgramOtaWifiOrCharging ? (4L * 60L * 60L * 1000L) : (24L * 60L * 60L * 1000L);
                if (!org.colgram.core.ColgramPowerGuard.isThermalThrottled(ApplicationLoader.applicationContext)
                        && nowMs - org.colgram.core.ColgramConfig.getLastAutoUpdateCheckMs() > colgramOtaIntervalMs) {""",
        "ApplicationLoader.java defer OTA update check on metered LTE and thermal throttle (CG44)",
        superseded_marker="// colgram-cg44-ota-cellular-thermal-defer",
    )

    # 7. MessagesController.java: skip speculative visible-dialog emoji/avatar & hot-media prefetches under cellular Smart/Ultra Saver.
    msg_ctrl = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        msg_ctrl,
        [
            """        android.content.Context ctx = ApplicationLoader.applicationContext;
        if (org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                || (ctx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(ctx))) {
            return;
        }""",
        ],
        """        android.content.Context ctx = ApplicationLoader.applicationContext;
        // colgram-cg44-skip-cellular-prefetch
        if (org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                || (!ApplicationLoader.isConnectedToWiFi() && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx))
                || (ctx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(ctx))) {
            return;
        }""",
        "MessagesController.colgramPrefetchVisibleDialogsMediaAndEmojis skip speculative cellular prefetch under Smart/Ultra Saver (CG44)",
        superseded_marker="// colgram-cg44-skip-cellular-prefetch",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        msg_ctrl,
        [
            """        if (DownloadController.isColgramBackgroundMeteredDietActive()
                || org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()) {
            return;
        }""",
        ],
        """        // colgram-cg44-skip-hotmedia-prefetch
        if (DownloadController.isColgramBackgroundMeteredDietActive()
                || org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                || (!ApplicationLoader.isConnectedToWiFi()
                        && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ApplicationLoader.applicationContext))) {
            return;
        }""",
        "MessagesController.colgramTriggerHotMediaPrefetch skip speculative cellular hot prefetch under Smart/Ultra Saver (CG44)",
        superseded_marker="// colgram-cg44-skip-hotmedia-prefetch",
    )

    _safe_patch_eol_variants(
        eol_patch_fn,
        msg_ctrl,
        [
            """        android.content.Context ctx = ApplicationLoader.applicationContext;
        // colgram-cg44-skip-cellular-prefetch
        if (org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                || (!ApplicationLoader.isConnectedToWiFi() && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx))
                || (ctx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(ctx))) {
            return;
        }
        TLRPC.User selfUser = getUserConfig().getCurrentUser();
        if (selfUser != null && selfUser.bot) {
            return;
        }
        try {
            org.telegram.ui.Components.AnimatedEmojiDrawable.EmojiDocumentFetcher fetcher =
                    org.telegram.ui.Components.AnimatedEmojiDrawable.getDocumentFetcher(currentAccount);
            fetcher.colgramPrewarmFromDatabaseIfAllowed();
            boolean prefetchAvatarsWifi = !org.colgram.core.ColgramDpiBypass.isCellularNetwork();
            int colgramMaxEmojiPrefetch = ApplicationLoader.isConnectedToWiFi() ? 64 : 16;
            java.util.HashSet<Long> emojiIds = new java.util.HashSet<>(32);
            int limit = Math.min(15, dialogs.size());
            for (int i = 0; i < limit; i++) {
                TLRPC.Dialog dialog = dialogs.get(i);
                if (dialog == null) {
                    continue;
                }
                long did = dialog.id;
                TLObject peerObj = null;
                if (DialogObject.isUserDialog(did)) {
                    TLRPC.User u = getUser(did);
                    if (u != null) {
                        peerObj = u;
                        long statusId = DialogObject.getEmojiStatusDocumentId(u.emoji_status);
                        if (statusId != 0 && emojiIds.size() < colgramMaxEmojiPrefetch) {
                            emojiIds.add(statusId);
                        }
                    }
                } else if (DialogObject.isChatDialog(did)) {
                    TLRPC.Chat c = getChat(-did);
                    if (c != null) {
                        peerObj = c;
                        long statusId = DialogObject.getEmojiStatusDocumentId(c.emoji_status);
                        if (statusId != 0 && emojiIds.size() < colgramMaxEmojiPrefetch) {
                            emojiIds.add(statusId);
                        }
                    }
                }
                ArrayList<MessageObject> msgs = dialogMessage.get(did);
                if (msgs != null && !msgs.isEmpty()) {
                    MessageObject topMsg = msgs.get(0);
                    if (topMsg != null && topMsg.messageOwner != null && topMsg.messageOwner.entities != null) {
                        ArrayList<TLRPC.MessageEntity> entities = topMsg.messageOwner.entities;
                        for (int e = 0; e < entities.size() && emojiIds.size() < colgramMaxEmojiPrefetch; e++) {
                            TLRPC.MessageEntity entity = entities.get(e);
                            if (entity instanceof TLRPC.TL_messageEntityCustomEmoji) {
                                long docId = ((TLRPC.TL_messageEntityCustomEmoji) entity).document_id;
                                if (docId != 0) {
                                    emojiIds.add(docId);
                                }
                            }
                        }
                    }
                }
                if (prefetchAvatarsWifi && peerObj != null) {
                    ImageLocation avatarLoc = ImageLocation.getForUserOrChat(currentAccount, peerObj, ImageLocation.TYPE_SMALL);
                    if (avatarLoc != null && avatarLoc.location != null) {
                        java.io.File existing = getFileLoader().getPathToAttach(avatarLoc.location, true);
                        if (existing == null || !existing.exists()) {
                            getFileLoader().loadFile(avatarLoc, peerObj, null, FileLoader.PRIORITY_NORMAL_UP, 1);
                        }
                    }
                }
            }
            for (Long docId : emojiIds) {
                fetcher.fetchDocument(docId, null);
            }
        } catch (Throwable ignored) {
        }""",
        ],
        """        android.content.Context ctx = ApplicationLoader.applicationContext;
        // colgram-cg44-skip-cellular-prefetch
        // colgram-cg64-visible-dialog-prefetch-guard
        if (org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                || (!ApplicationLoader.isConnectedToWiFi() && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx))
                || (ctx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(ctx))) {
            return;
        }
        TLRPC.User selfUser = getUserConfig().getCurrentUser();
        if (selfUser != null && selfUser.bot) {
            return;
        }
        try {
            int limit = Math.min(15, dialogs.size());
            long colgramFp = 17L;
            for (int i = 0; i < limit; i++) {
                TLRPC.Dialog dFp = dialogs.get(i);
                if (dFp != null) {
                    colgramFp = 31L * colgramFp + dFp.id;
                    colgramFp = 31L * colgramFp + dFp.top_message;
                }
            }
            long colgramNowMs = android.os.SystemClock.elapsedRealtime();
            if (colgramFp == colgramLastVisiblePrefetchFp && colgramLastVisiblePrefetchMs > 0L
                    && colgramNowMs >= colgramLastVisiblePrefetchMs
                    && (colgramNowMs - colgramLastVisiblePrefetchMs) < 30_000L) {
                return;
            }
            colgramLastVisiblePrefetchFp = colgramFp;
            colgramLastVisiblePrefetchMs = colgramNowMs;
            org.telegram.ui.Components.AnimatedEmojiDrawable.EmojiDocumentFetcher fetcher =
                    org.telegram.ui.Components.AnimatedEmojiDrawable.getDocumentFetcher(currentAccount);
            fetcher.colgramPrewarmFromDatabaseIfAllowed();
            boolean colgramWarmCoolLock = ctx != null && org.colgram.core.ColgramPowerGuard.isWarmOrHotThermal(ctx);
            boolean prefetchAvatarsWifi = !colgramWarmCoolLock && !org.colgram.core.ColgramDpiBypass.isCellularNetwork();
            int colgramMaxEmojiPrefetch = ApplicationLoader.isConnectedToWiFi() ? 64 : 16;
            java.util.HashSet<Long> emojiIds = new java.util.HashSet<>(32);
            final java.util.ArrayList<android.util.Pair<ImageLocation, TLObject>> colgramAvatarCandidates =
                    prefetchAvatarsWifi ? new java.util.ArrayList<>(limit) : null;
            for (int i = 0; i < limit; i++) {
                TLRPC.Dialog dialog = dialogs.get(i);
                if (dialog == null) {
                    continue;
                }
                long did = dialog.id;
                TLObject peerObj = null;
                if (DialogObject.isUserDialog(did)) {
                    TLRPC.User u = getUser(did);
                    if (u != null) {
                        peerObj = u;
                        long statusId = DialogObject.getEmojiStatusDocumentId(u.emoji_status);
                        if (statusId != 0 && emojiIds.size() < colgramMaxEmojiPrefetch) {
                            emojiIds.add(statusId);
                        }
                    }
                } else if (DialogObject.isChatDialog(did)) {
                    TLRPC.Chat c = getChat(-did);
                    if (c != null) {
                        peerObj = c;
                        long statusId = DialogObject.getEmojiStatusDocumentId(c.emoji_status);
                        if (statusId != 0 && emojiIds.size() < colgramMaxEmojiPrefetch) {
                            emojiIds.add(statusId);
                        }
                    }
                }
                ArrayList<MessageObject> msgs = dialogMessage.get(did);
                if (msgs != null && !msgs.isEmpty()) {
                    MessageObject topMsg = msgs.get(0);
                    if (topMsg != null && topMsg.messageOwner != null && topMsg.messageOwner.entities != null) {
                        ArrayList<TLRPC.MessageEntity> entities = topMsg.messageOwner.entities;
                        for (int e = 0; e < entities.size() && emojiIds.size() < colgramMaxEmojiPrefetch; e++) {
                            TLRPC.MessageEntity entity = entities.get(e);
                            if (entity instanceof TLRPC.TL_messageEntityCustomEmoji) {
                                long docId = ((TLRPC.TL_messageEntityCustomEmoji) entity).document_id;
                                if (docId != 0) {
                                    emojiIds.add(docId);
                                }
                            }
                        }
                    }
                }
                if (colgramAvatarCandidates != null && peerObj != null) {
                    ImageLocation avatarLoc = ImageLocation.getForUserOrChat(currentAccount, peerObj, ImageLocation.TYPE_SMALL);
                    if (avatarLoc != null && avatarLoc.location != null) {
                        colgramAvatarCandidates.add(new android.util.Pair<>(avatarLoc, peerObj));
                    }
                }
            }
            for (Long docId : emojiIds) {
                fetcher.fetchDocument(docId, null);
            }
            if (colgramAvatarCandidates != null && !colgramAvatarCandidates.isEmpty()) {
                Utilities.globalQueue.postRunnable(() -> {
                    try {
                        for (int i = 0; i < colgramAvatarCandidates.size(); i++) {
                            android.util.Pair<ImageLocation, TLObject> pair = colgramAvatarCandidates.get(i);
                            java.io.File existing = getFileLoader().getPathToAttach(pair.first.location, true);
                            if (existing == null || !existing.isFile()) {
                                getFileLoader().loadFile(pair.first, pair.second, null, FileLoader.PRIORITY_NORMAL_UP, 1);
                            }
                        }
                    } catch (Throwable ignored) {}
                });
            }
        } catch (Throwable ignored) {
        }""",
        "MessagesController.colgramPrefetchVisibleDialogsMediaAndEmojis 30s fingerprint guard, off-UI isFile() & warm avatar skip (CG64)",
        superseded_marker="// colgram-cg64-visible-dialog-prefetch-guard",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        msg_ctrl,
        [
            "    private void colgramPrefetchVisibleDialogsMediaAndEmojis(ArrayList<TLRPC.Dialog> dialogs) {",
        ],
        """    private long colgramLastVisiblePrefetchFp = 0L;
    private long colgramLastVisiblePrefetchMs = 0L;

    private void colgramPrefetchVisibleDialogsMediaAndEmojis(ArrayList<TLRPC.Dialog> dialogs) {""",
        "MessagesController add CG64 visible dialog prefetch fingerprint/cooldown fields",
        superseded_marker="private long colgramLastVisiblePrefetchFp = 0L;",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        msg_ctrl,
        [
            """        // colgram-cg44-skip-hotmedia-prefetch
        if (DownloadController.isColgramBackgroundMeteredDietActive()
                || org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                || (!ApplicationLoader.isConnectedToWiFi()
                        && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(ApplicationLoader.applicationContext))) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            SerializedData sd = null;
            TLRPC.MessageMedia parsed = null;
            try {
                byte[] raw = android.util.Base64.decode(mediaTlB64, android.util.Base64.DEFAULT);
                sd = new SerializedData(raw);
                parsed = TLRPC.MessageMedia.TLdeserialize(sd, sd.readInt32(false), false);
            } catch (Throwable ignored) {
            } finally {
                if (sd != null) { try { sd.cleanup(); } catch (Throwable ignored) {} }
            }
            if (parsed == null) return;
            final TLRPC.MessageMedia media = parsed;
            boolean colgramWifiHot = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
            TLRPC.PhotoSize bestPs = null;
            String expectedAttach = null;
            if (media.photo != null && media.photo.sizes != null) {
                int colgramAutoMask = colgramWifiHot ? -1 : getDownloadController().getAutodownloadMask();
                boolean colgramPhotoAutoAllowed = colgramWifiHot
                        || (colgramAutoMask != 0 && ((did > 0L ? (colgramAutoMask & 0x0101) : (colgramAutoMask & 0x01010000)) != 0));
                if (colgramPhotoAutoAllowed) {
                    bestPs = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, colgramWifiHot ? AndroidUtilities.getPhotoSize() : 800, false, null, true);
                    if (bestPs == null) {
                        for (int i = media.photo.sizes.size() - 1; i >= 0; i--) {
                            TLRPC.PhotoSize ps = media.photo.sizes.get(i);
                            if (ps != null && !(ps instanceof TLRPC.TL_photoStrippedSize) && !(ps instanceof TLRPC.TL_photoPathSize)) {
                                bestPs = ps;
                                break;
                            }
                        }
                    }
                    if (bestPs != null && (colgramWifiHot || (bestPs.size > 0 && bestPs.size <= 256 * 1024))) {
                        expectedAttach = FileLoader.getAttachFileName(bestPs);
                    }
                }
            } else if (media.document != null) {
                long colgramHotCap = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI
                        ? 25L * 1024L * 1024L : 0L;
                if (colgramHotCap > 0L && media.document.size <= colgramHotCap) {
                    expectedAttach = FileLoader.getAttachFileName(media.document);
                }
            }
            if (expectedAttach == null || expectedAttach.isEmpty()) return;
            final String targetAttach = expectedAttach;
            final TLRPC.PhotoSize finalPs = bestPs;
            final NotificationCenter nc = getNotificationCenter();
            final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean(false);
            final NotificationCenter.NotificationCenterDelegate[] obs = new NotificationCenter.NotificationCenterDelegate[1];
            obs[0] = (id, acc, args) -> {
                if (args == null || args.length == 0 || !targetAttach.equals(args[0])) return;
                if (!finished.compareAndSet(false, true)) return;
                nc.removeObserver(obs[0], NotificationCenter.fileLoaded);
                nc.removeObserver(obs[0], NotificationCenter.fileLoadFailed);
                if (id == NotificationCenter.fileLoaded) {
                    java.io.File f = colgramFindExistingMediaFile(null, media);
                    if (f != null && f.isFile() && f.length() > 0) {
                        org.colgram.core.ColgramHookHandler.backfillMediaRevisionFileAsync(
                                did, msgId, remoteId, f.getAbsolutePath(), fileName, f.length());
                    }
                }
            };
            nc.addObserver(obs[0], NotificationCenter.fileLoaded);
            nc.addObserver(obs[0], NotificationCenter.fileLoadFailed);
            AndroidUtilities.runOnUIThread(() -> {
                if (finished.compareAndSet(false, true)) {
                    nc.removeObserver(obs[0], NotificationCenter.fileLoaded);
                    nc.removeObserver(obs[0], NotificationCenter.fileLoadFailed);
                }
            }, 25000L);
            if (finalPs != null && media.photo != null) {
                getFileLoader().loadFile(ImageLocation.getForPhoto(finalPs, media.photo), "colgram_hot_hist", "jpg", FileLoader.PRIORITY_NORMAL, 1);
            } else if (media.document != null) {
                getFileLoader().loadFile(media.document, "colgram_hot_hist", FileLoader.PRIORITY_NORMAL, 0);
            }
        });""",
        ],
        """        // colgram-cg44-skip-hotmedia-prefetch
        // colgram-cg64-hotmedia-offui-gated
        final android.content.Context colgramHotCtx = ApplicationLoader.applicationContext;
        if (DownloadController.isColgramBackgroundMeteredDietActive()
                || org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()
                || (!ApplicationLoader.isConnectedToWiFi()
                        && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(colgramHotCtx))) {
            return;
        }
        final boolean colgramHotMuted = isDialogMuted(did, 0);
        if (!org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, colgramHotMuted)) {
            return;
        }
        final boolean colgramHotPm = did > 0L || org.colgram.core.ColgramHookHandler.isEncryptedDialogId(did);
        if (!colgramHotPm && colgramHotMuted) {
            TLRPC.Chat colgramHotChat = getChat(-did);
            if (colgramHotChat != null && ChatObject.isChannelAndNotMegaGroup(colgramHotChat)) {
                return;
            }
        }
        Utilities.globalQueue.postRunnable(() -> {
            SerializedData sd = null;
            TLRPC.MessageMedia parsed = null;
            try {
                byte[] raw = android.util.Base64.decode(mediaTlB64, android.util.Base64.DEFAULT);
                sd = new SerializedData(raw);
                parsed = TLRPC.MessageMedia.TLdeserialize(sd, sd.readInt32(false), false);
            } catch (Throwable ignored) {
            } finally {
                if (sd != null) { try { sd.cleanup(); } catch (Throwable ignored) {} }
            }
            if (parsed == null) return;
            final TLRPC.MessageMedia media = parsed;
            boolean colgramWifiHot = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
            boolean colgramScreenOffOrWarm = !ApplicationLoader.isScreenOn
                    || ApplicationLoader.mainInterfacePaused
                    || (colgramHotCtx != null && org.colgram.core.ColgramPowerGuard.isWarmOrHotThermal(colgramHotCtx));
            TLRPC.PhotoSize bestPs = null;
            String expectedAttach = null;
            if (media.photo != null && media.photo.sizes != null) {
                int colgramAutoMask = colgramWifiHot ? -1 : getDownloadController().getAutodownloadMask();
                boolean colgramPhotoAutoAllowed = colgramWifiHot
                        || (colgramAutoMask != 0 && ((did > 0L ? (colgramAutoMask & 0x0101) : (colgramAutoMask & 0x01010000)) != 0));
                if (colgramPhotoAutoAllowed) {
                    bestPs = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, colgramWifiHot ? AndroidUtilities.getPhotoSize() : 800, false, null, true);
                    if (bestPs == null) {
                        for (int i = media.photo.sizes.size() - 1; i >= 0; i--) {
                            TLRPC.PhotoSize ps = media.photo.sizes.get(i);
                            if (ps != null && !(ps instanceof TLRPC.TL_photoStrippedSize) && !(ps instanceof TLRPC.TL_photoPathSize)) {
                                bestPs = ps;
                                break;
                            }
                        }
                    }
                    if (bestPs != null && (colgramWifiHot || (bestPs.size > 0 && bestPs.size <= 256 * 1024))) {
                        expectedAttach = FileLoader.getAttachFileName(bestPs);
                    }
                }
            } else if (media.document != null) {
                long colgramHotCap = colgramWifiHot
                        ? ((!colgramHotPm && colgramScreenOffOrWarm) ? (8L * 1024L * 1024L) : (25L * 1024L * 1024L))
                        : 0L;
                if (colgramHotCap > 0L && media.document.size <= colgramHotCap) {
                    expectedAttach = FileLoader.getAttachFileName(media.document);
                }
            }
            if (expectedAttach == null || expectedAttach.isEmpty()) return;
            final String targetAttach = expectedAttach;
            final TLRPC.PhotoSize finalPs = bestPs;
            final int colgramPriority = (!colgramHotPm && colgramScreenOffOrWarm)
                    ? FileLoader.PRIORITY_LOW : FileLoader.PRIORITY_NORMAL;
            AndroidUtilities.runOnUIThread(() -> {
                final NotificationCenter nc = getNotificationCenter();
                final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean(false);
                final NotificationCenter.NotificationCenterDelegate[] obs = new NotificationCenter.NotificationCenterDelegate[1];
                obs[0] = (id, acc, args) -> {
                    if (args == null || args.length == 0 || !targetAttach.equals(args[0])) return;
                    if (!finished.compareAndSet(false, true)) return;
                    nc.removeObserver(obs[0], NotificationCenter.fileLoaded);
                    nc.removeObserver(obs[0], NotificationCenter.fileLoadFailed);
                    if (id == NotificationCenter.fileLoaded) {
                        Utilities.globalQueue.postRunnable(() -> {
                            java.io.File f = colgramFindExistingMediaFile(null, media);
                            if (f != null && f.isFile() && f.length() > 0) {
                                org.colgram.core.ColgramHookHandler.backfillMediaRevisionFileAsync(
                                        did, msgId, remoteId, f.getAbsolutePath(), fileName, f.length());
                            }
                        });
                    }
                };
                nc.addObserver(obs[0], NotificationCenter.fileLoaded);
                nc.addObserver(obs[0], NotificationCenter.fileLoadFailed);
                AndroidUtilities.runOnUIThread(() -> {
                    if (finished.compareAndSet(false, true)) {
                        nc.removeObserver(obs[0], NotificationCenter.fileLoaded);
                        nc.removeObserver(obs[0], NotificationCenter.fileLoadFailed);
                    }
                }, 25000L);
                if (finalPs != null && media.photo != null) {
                    getFileLoader().loadFile(ImageLocation.getForPhoto(finalPs, media.photo), "colgram_hot_hist", "jpg", colgramPriority, 1);
                } else if (media.document != null) {
                    getFileLoader().loadFile(media.document, "colgram_hot_hist", colgramPriority, 0);
                }
            });
        });""",
        "MessagesController.colgramTriggerHotMediaPrefetch move Base64/TL off UI thread, gate muted broadcast channels & cap screen-off/warm Wi-Fi non-PM at 8MB PRIORITY_LOW (CG64)",
        superseded_marker="// colgram-cg64-hotmedia-offui-gated",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        msg_ctrl,
        [
            """                            if (colgramNewId != 0L && colgramEditMsg.media != null) {
                                colgramSnapshotLiveMessageMedia(did, colgramEditMsg);
                            }""",
        ],
        """                            // colgram-cg64-async-edit-snapshot
                            if (colgramNewId != 0L && colgramEditMsg.media != null) {
                                colgramSnapshotLiveMessageMediaAsync(did, colgramEditMsg);
                            }""",
        "MessagesController.java switch edit live media snapshot to colgramSnapshotLiveMessageMediaAsync off stageQueue (CG64)",
        superseded_marker="// colgram-cg64-async-edit-snapshot",
    )

    # 8. JobIntentService.java: coalesce KeepAliveJob#1000 with a 60s overrideDeadline window
    #    (eliminates 0ms Doze-bypass storm & JobInfo 0ms warning spam on KeepAliveJob#1000; CG59+CG64.4).
    job_intent_service = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "support", "JobIntentService.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        job_intent_service,
        [
            """            JobInfo.Builder b = new JobInfo.Builder(jobId, mComponentName);
            // colgram-cg59-keepalive-no-0ms-constraint-warn
            mJobInfo = b.setOverrideDeadline(0).build();""",
            """            JobInfo.Builder b = new JobInfo.Builder(jobId, mComponentName);
            mJobInfo = b.setOverrideDeadline(0).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build();""",
        ],
        """            JobInfo.Builder b = new JobInfo.Builder(jobId, mComponentName);
            // colgram-cg59-keepalive-no-0ms-constraint-warn
            // colgram-cg644-keepalive-coalesce-window
            mJobInfo = b.setOverrideDeadline(jobId == 1000 ? 60_000L : 0L).build();""",
        "JobIntentService.java coalesce KeepAliveJob#1000 with 60s overrideDeadline without NETWORK_TYPE_ANY (CG59+CG64.4)",
        superseded_marker="// colgram-cg644-keepalive-coalesce-window",
    )

    # 8b. KeepAliveJob.java: skip enqueue when ColgramForegroundService is already alive AND connected,
    #     coalesce back-to-back enqueues >=15s under sync lock, and clear startingJob on error (CG64.4+CG64.7).
    keep_alive_job = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "KeepAliveJob.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        keep_alive_job,
        [
            """    private static volatile boolean startingJob;
    private static volatile long colgramLastEnqueueElapsedMs;
    private static final Object sync = new Object();

    public static void startJob() {
        // colgram-cg644-keepalive-guard-coalesce
        if (org.colgram.core.ColgramForegroundService.isServiceRunning()) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            if (org.colgram.core.ColgramForegroundService.isServiceRunning()) {
                return;
            }
            try {
                long colgramNowMs = android.os.SystemClock.elapsedRealtime();
                synchronized (sync) {
                    if (startingJob || countDownLatch != null) {
                        return;
                    }
                    if (colgramLastEnqueueElapsedMs > 0L
                            && colgramNowMs >= colgramLastEnqueueElapsedMs
                            && (colgramNowMs - colgramLastEnqueueElapsedMs) < 15_000L) {
                        return;
                    }
                    startingJob = true;
                    colgramLastEnqueueElapsedMs = colgramNowMs;
                }
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("starting keep-alive job");
                }
                enqueueWork(ApplicationLoader.applicationContext, KeepAliveJob.class, 1000, new Intent());
            } catch (Exception ignore) {
                synchronized (sync) {
                    startingJob = false;
                }
            }
        });
    }""",
            """    private static volatile boolean startingJob;
    private static final Object sync = new Object();

    public static void startJob() {
        Utilities.globalQueue.postRunnable(() -> {
            if (startingJob || countDownLatch != null) {
                return;
            }
            try {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("starting keep-alive job");
                }
                synchronized (sync) {
                    startingJob = true;
                }
                enqueueWork(ApplicationLoader.applicationContext, KeepAliveJob.class, 1000, new Intent());
            } catch (Exception ignore) {

            }
        });
    }""",
        ],
        """    private static volatile boolean startingJob;
    private static volatile long colgramLastEnqueueElapsedMs;
    private static final Object sync = new Object();

    public static void startJob() {
        // colgram-cg644-keepalive-guard-coalesce
        // colgram-cg647-keepalive-no-skip-dead
        if (org.colgram.core.ColgramForegroundService.isServiceRunning()
                && org.colgram.core.ColgramProxyManager.isTelegramConnected()) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            if (org.colgram.core.ColgramForegroundService.isServiceRunning()
                    && org.colgram.core.ColgramProxyManager.isTelegramConnected()) {
                return;
            }
            try {
                long colgramNowMs = android.os.SystemClock.elapsedRealtime();
                synchronized (sync) {
                    if (startingJob || countDownLatch != null) {
                        return;
                    }
                    if (colgramLastEnqueueElapsedMs > 0L
                            && colgramNowMs >= colgramLastEnqueueElapsedMs
                            && (colgramNowMs - colgramLastEnqueueElapsedMs) < 15_000L) {
                        return;
                    }
                    startingJob = true;
                    colgramLastEnqueueElapsedMs = colgramNowMs;
                }
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("starting keep-alive job");
                }
                enqueueWork(ApplicationLoader.applicationContext, KeepAliveJob.class, 1000, new Intent());
            } catch (Exception ignore) {
                synchronized (sync) {
                    startingJob = false;
                }
            }
        });
    }""",
        "KeepAliveJob.java skip only when FGS running AND Telegram connected, coalesce >=15s (CG64.4+CG64.7)",
        superseded_marker="// colgram-cg647-keepalive-no-skip-dead",
    )

    # 8c. MusicPlayerService.java: eliminate 9h+ zombie FGS by stopping foreground + self on onStop()
    #     and returning START_NOT_STICKY on null messageObject and fallback return (CG64.4).
    music_service = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MusicPlayerService.java"
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        music_service,
        [
            """                @Override
                public void onStop() {
                    //stopSelf();
                }""",
        ],
        """                @Override
                public void onStop() {
                    // colgram-cg644-music-onstop-cleanup
                    stopForeground(true);
                    foregroundServiceIsStarted = false;
                    stopSelf();
                }""",
        "MusicPlayerService.java stop foreground and self in MediaSession.onStop() (CG64.4)",
        superseded_marker="// colgram-cg644-music-onstop-cleanup",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        music_service,
        [
            """            MessageObject messageObject = MediaController.getInstance().getPlayingMessageObject();
            if (messageObject == null) {
                AndroidUtilities.runOnUIThread(this::stopSelf);
                return START_STICKY;
            }""",
        ],
        """            MessageObject messageObject = MediaController.getInstance().getPlayingMessageObject();
            if (messageObject == null) {
                // colgram-cg644-music-start-not-sticky-null
                stopForeground(true);
                foregroundServiceIsStarted = false;
                AndroidUtilities.runOnUIThread(this::stopSelf);
                return START_NOT_STICKY;
            }""",
        "MusicPlayerService.java stop foreground and return START_NOT_STICKY when messageObject is null (CG64.4)",
        superseded_marker="// colgram-cg644-music-start-not-sticky-null",
    )
    _safe_patch_eol_variants(
        eol_patch_fn,
        music_service,
        [
            """            createNotification(messageObject, false);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return START_STICKY;
    }""",
        ],
        """            createNotification(messageObject, false);
        } catch (Exception e) {
            e.printStackTrace();
        }
        // colgram-cg644-music-start-not-sticky-fallback
        return START_NOT_STICKY;
    }""",
        "MusicPlayerService.java return START_NOT_STICKY fallback to prevent zombie restarts (CG64.4)",
        superseded_marker="// colgram-cg644-music-start-not-sticky-fallback",
    )

    # 9. ChatActivity.java: Cool-Lock adaptive scroll-blur interval & decorative pause (CG61).
    #    Cool (<35C, ECO_SMART): 16ms (identical 60Hz). Warm/Cool-Lock: 33ms. Hot/ULTRA/PowerSave/Doze: skip scroll blur.
    chat_activity = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ChatActivity.java"
    )
    if os.path.isfile(chat_activity):
        with open(chat_activity, "r", encoding="utf-8", errors="ignore") as _f:
            _chat_norm = _f.read().replace("\r\n", "\n")
        if "invalidateMergedVisibleBlurredPositionsAndSourcesImpl(int flags)" in _chat_norm:
            _safe_patch_eol_variants(
                eol_patch_fn,
                chat_activity,
                [
                    """    private long colgramLastChatBlurMs;

    private void invalidateMergedVisibleBlurredPositionsAndSourcesImpl(int flags) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || scrollableViewNoiseSuppressor == null) {
            return;
        }
        final boolean immediate = BitwiseUtils.hasFlag(flags, BLUR_INVALIDATE_FLAG_CLIP)
                || BitwiseUtils.hasFlag(flags, BLUR_INVALIDATE_FLAG_POSITIONS);
        final long nowMs = android.os.SystemClock.uptimeMillis();
        if (!immediate && nowMs - colgramLastChatBlurMs < 16L) {
            return;
        }
        colgramLastChatBlurMs = nowMs;

        if (BitwiseUtils.hasFlag(flags, BLUR_INVALIDATE_FLAG_CLIP)) {""",
                    """    private void invalidateMergedVisibleBlurredPositionsAndSourcesImpl(int flags) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || scrollableViewNoiseSuppressor == null) {
            return;
        }

        if (BitwiseUtils.hasFlag(flags, BLUR_INVALIDATE_FLAG_CLIP)) {""",
                ],
                """    private long colgramLastChatBlurMs;

    private void invalidateMergedVisibleBlurredPositionsAndSourcesImpl(int flags) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || scrollableViewNoiseSuppressor == null) {
            return;
        }
        final boolean immediate = BitwiseUtils.hasFlag(flags, BLUR_INVALIDATE_FLAG_CLIP)
                || BitwiseUtils.hasFlag(flags, BLUR_INVALIDATE_FLAG_POSITIONS);
        // colgram-cg61-chat-blur-cool-lock
        final android.content.Context colgramBlurCtx = getParentActivity();
        if (!immediate && colgramBlurCtx != null
                && org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {
            return;
        }
        final long nowMs = android.os.SystemClock.uptimeMillis();
        if (!immediate && nowMs - colgramLastChatBlurMs < 16L) {
            return;
        }
        final long colgramBlurIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);
        if (!immediate && colgramBlurIntervalMs > 16L && nowMs - colgramLastChatBlurMs < colgramBlurIntervalMs) {
            return;
        }
        colgramLastChatBlurMs = nowMs;

        if (BitwiseUtils.hasFlag(flags, BLUR_INVALIDATE_FLAG_CLIP)) {""",
                "ChatActivity.java Cool-Lock adaptive scroll-blur interval and decorative pause (CG61)",
                superseded_marker="// colgram-cg61-chat-blur-cool-lock",
            )

    # 10. DialogsActivity.java: Cool-Lock adaptive blur3_InvalidateBlur gate + edge-effect postOnAnimation skip (CG61).
    dialogs_activity = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "DialogsActivity.java"
    )
    if os.path.isfile(dialogs_activity):
        with open(dialogs_activity, "r", encoding="utf-8", errors="ignore") as _f:
            _dlg_norm = _f.read().replace("\r\n", "\n")
        if "private void blur3_InvalidateBlur() {" in _dlg_norm:
            _safe_patch_eol_variants(
                eol_patch_fn,
                dialogs_activity,
                [
                    """    private void blur3_InvalidateBlur() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || scrollableViewNoiseSuppressor == null || fragmentView == null || actionBar == null) {
            return;
        }""",
                ],
                """    private long colgramLastBlur3InvalidateMs;

    private void blur3_InvalidateBlur() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || scrollableViewNoiseSuppressor == null || fragmentView == null || actionBar == null) {
            return;
        }
        // colgram-cg61-dialogs-blur-cool-lock
        final android.content.Context colgramBlurCtx = getParentActivity();
        final boolean colgramBlurActive = SharedConfig.chatBlurEnabled()
                && BlurredBackgroundProviderImpl.checkBlurEnabled(currentAccount, resourceProvider);
        if (colgramBlurActive) {
            if (colgramBlurCtx != null
                    && org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(colgramBlurCtx)) {
                return;
            }
            final long colgramNowMs = android.os.SystemClock.uptimeMillis();
            final long colgramMinIntervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(colgramBlurCtx);
            if (colgramLastBlur3InvalidateMs > 0L
                    && colgramNowMs >= colgramLastBlur3InvalidateMs
                    && (colgramNowMs - colgramLastBlur3InvalidateMs) < colgramMinIntervalMs) {
                return;
            }
            colgramLastBlur3InvalidateMs = colgramNowMs;
        } else {
            colgramLastBlur3InvalidateMs = 0L;
        }""",
                "DialogsActivity.java Cool-Lock adaptive gate inside blur3_InvalidateBlur across all scroll/animation call sites (CG61)",
                superseded_marker="// colgram-cg61-dialogs-blur-cool-lock",
            )
        if "addEdgeEffectListener(() -> viewPage.listView.postOnAnimation(this::blur3_InvalidateBlur))" in _dlg_norm:
            _safe_patch_eol_variants(
                eol_patch_fn,
                dialogs_activity,
                [
                    """            viewPage.listView.addEdgeEffectListener(() -> viewPage.listView.postOnAnimation(this::blur3_InvalidateBlur));""",
                ],
                """            viewPage.listView.addEdgeEffectListener(() -> {
                // colgram-cg61-dialogs-edge-blur-gate
                if (org.colgram.core.ColgramOptimizer.shouldPauseDecorativeAnimations(getParentActivity())) {
                    return;
                }
                viewPage.listView.postOnAnimation(this::blur3_InvalidateBlur);
            });""",
                "DialogsActivity.java skip edge-effect postOnAnimation blur wakeup when decorative animations paused (CG61)",
                superseded_marker="// colgram-cg61-dialogs-edge-blur-gate",
            )

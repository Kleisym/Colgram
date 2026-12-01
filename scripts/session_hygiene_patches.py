"""Workstream A Telegram-Src session hygiene & anti-detect patches (AD-01..AD-11)."""
from __future__ import annotations

import os
import re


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


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    """Apply all Workstream A anti-detect & session hygiene patches cleanly and 2-pass idempotently."""
    # 1. ConnectionsManager.cpp: NEVER serialize loopback TL_inputClientProxy (127.0.0.1 / ::1 / localhost) (AD-04).
    conn_cpp = os.path.join(repo_path, "TMessagesProj", "jni", "tgnet", "ConnectionsManager.cpp")
    _patch_eol_variants(
        eol_patch_fn,
        conn_cpp,
        [
            """            if (!proxyAddress.empty() && !proxySecret.empty()) {
                request->flags |= 1;
                request->proxy = std::make_unique<TL_inputClientProxy>();
                request->proxy->address = proxyAddress;
                request->proxy->port = proxyPort;
            }"""
        ],
        """            bool isLoopbackProxy = false;
            if (!proxyAddress.empty()) {
                std::string proxyAddrLower;
                proxyAddrLower.reserve(proxyAddress.size());
                for (unsigned char ch : proxyAddress) {
                    proxyAddrLower.push_back((ch >= 'A' && ch <= 'Z') ? static_cast<char>(ch + 32) : static_cast<char>(ch));
                }
                isLoopbackProxy = proxyAddrLower == "localhost"
                        || proxyAddrLower == "::1"
                        || proxyAddrLower == "[::1]"
                        || proxyAddrLower == "0:0:0:0:0:0:0:1"
                        || proxyAddrLower == "0.0.0.0"
                        || proxyAddrLower.rfind("127.", 0) == 0
                        || proxyAddrLower.rfind("::ffff:127.", 0) == 0;
            }
            if (!proxyAddress.empty() && !proxySecret.empty() && !isLoopbackProxy) {
                request->flags |= 1;
                request->proxy = std::make_unique<TL_inputClientProxy>();
                request->proxy->address = proxyAddress;
                request->proxy->port = proxyPort;
            }""",
        "ConnectionsManager.cpp guard TL_inputClientProxy against loopback proxy leak",
    )

    # 2. BuildVars.java: support build-time COLGRAM_API_ID / COLGRAM_API_HASH env override + SUPPORTS_PASSKEYS = false (AD-01/AD-06).
    build_vars = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "BuildVars.java")
    env_api_id = os.environ.get("COLGRAM_API_ID", "").strip()
    env_api_hash = os.environ.get("COLGRAM_API_HASH", "").strip()
    if env_api_id.isdigit() and int(env_api_id) > 0 and env_api_hash and os.path.exists(build_vars):
        with open(build_vars, "r", encoding="utf-8", errors="ignore") as f:
            bv_norm = f.read().replace("\r\n", "\n")
        m_id = re.search(r"^(    public static int APP_ID = .*?;[^\n]*)$", bv_norm, re.MULTILINE)
        m_hash = re.search(r'^(    public static String APP_HASH = ".*?";[^\n]*)$', bv_norm, re.MULTILINE)
        if m_id and m_hash:
            old_api_block = f"{m_id.group(1)}\n{m_hash.group(1)}"
            new_api_block = (
                f"    public static int APP_ID = {int(env_api_id)};\n"
                f'    public static String APP_HASH = "{env_api_hash}";'
            )
            eol_patch_fn(build_vars, old_api_block, new_api_block, "BuildVars.java inject COLGRAM_API_ID/COLGRAM_API_HASH")
    _patch_eol_variants(
        eol_patch_fn,
        build_vars,
        [
            """    // works only on official app ids, disable on your forks
    public static boolean SUPPORTS_PASSKEYS = true;""",
            """    public static boolean SUPPORTS_PASSKEYS = true;""",
        ],
        """    // works only on official app ids, disable on your forks
    public static boolean SUPPORTS_PASSKEYS = false;""",
        "BuildVars.java disable SUPPORTS_PASSKEYS",
    )

    # 3. UserConfig.java: remove forced global premium stub in BOTH hasPremiumOnAccounts() and isPremium() (AD-05).
    user_config = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "UserConfig.java")
    _patch_eol_variants(
        eol_patch_fn,
        user_config,
        [
            """    public static boolean hasPremiumOnAccounts() {
        if (true) return true;
        for (int a = 0; a < MAX_ACCOUNT_COUNT; a++) {"""
        ],
        """    public static boolean hasPremiumOnAccounts() {
        for (int a = 0; a < MAX_ACCOUNT_COUNT; a++) {""",
        "UserConfig.java remove hardcoded hasPremiumOnAccounts()=true",
    )
    _patch_eol_variants(
        eol_patch_fn,
        user_config,
        [
            """    public boolean isPremium() {
        if (true) return true;
        TLRPC.User user = currentUser;"""
        ],
        """    public boolean isPremium() {
        TLRPC.User user = currentUser;""",
        "UserConfig.java remove hardcoded isPremium()=true",
    )

    # 4. ApplicationLoader.java & PushListenerController.java: replace custom "__FIREBASE_DISABLED__" with upstream "__FIREBASE_FAILED__" (AD-01).
    app_loader = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "ApplicationLoader.java")
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """            if (a == 0) {
                ConnectionsManager.getInstance(a);
                SharedConfig.pushStringStatus = "__FIREBASE_DISABLED__";
            } else {"""
        ],
        """            if (a == 0) {
                ConnectionsManager.getInstance(a);
                SharedConfig.pushStringStatus = "__FIREBASE_FAILED__";
            } else {""",
        "ApplicationLoader.java replace __FIREBASE_DISABLED__ with upstream __FIREBASE_FAILED__",
    )
    push_ctrl = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "PushListenerController.java")
    _patch_eol_variants(
        eol_patch_fn,
        push_ctrl,
        [
            """                    if (true) {
                        SharedConfig.pushStringStatus = "__FIREBASE_DISABLED__";
                        return;
                    }"""
        ],
        """                    if (true) {
                        SharedConfig.pushStringStatus = "__FIREBASE_FAILED__";
                        return;
                    }""",
        "PushListenerController.java replace __FIREBASE_DISABLED__ with upstream __FIREBASE_FAILED__",
    )

    # 5. MessagesController.java: coalesce scheduleGhostOfflineAfterActivity() to single >=5s debounced updateStatus(offline=true) (AD-11).
    msgs_ctrl = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java")
    _patch_eol_variants(
        eol_patch_fn,
        msgs_ctrl,
        [
            """    private final Runnable colgramGhostOfflineRunnable = () -> sendColgramGhostOfflineNow();
    private final Runnable colgramGhostOfflineConfirmRunnable = () -> sendColgramGhostOfflineNow();

    /**
     * Re-asserts {@code account.updateStatus(offline=true)} after sending any message/media/reaction
     * (since Telegram servers automatically mark an account online on send) or when toggling Ghost Mode ON.
     */
    public void scheduleGhostOfflineAfterActivity() {
        if (!getUserConfig().isClientActivated()) {
            return;
        }
        if (!org.colgram.core.ColgramHookHandler.shouldStayOffline()) {
            return;
        }
        offlineSent = false;
        statusSettingState = 0;
        Utilities.stageQueue.cancelRunnable(colgramGhostOfflineRunnable);
        Utilities.stageQueue.cancelRunnable(colgramGhostOfflineConfirmRunnable);
        Utilities.stageQueue.postRunnable(colgramGhostOfflineRunnable, 220L);
        Utilities.stageQueue.postRunnable(colgramGhostOfflineConfirmRunnable, 1850L);
    }

    private void sendColgramGhostOfflineNow() {
        if (!getUserConfig().isClientActivated()) {
            return;
        }
        if (!org.colgram.core.ColgramHookHandler.shouldStayOffline()) {
            return;
        }
        statusSettingState = 2;
        if (statusRequest != 0) {
            getConnectionsManager().cancelRequest(statusRequest, true);
        }
        TL_account.updateStatus req = new TL_account.updateStatus();
        req.offline = true;
        statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {"""
        ],
        """    private final Runnable colgramGhostOfflineRunnable = () -> sendColgramGhostOfflineNow();
    private long colgramLastGhostOfflineAtMs;

    /**
     * Re-asserts {@code account.updateStatus(offline=true)} after sending activity using a single
     * debounced timer with a >=5s minimum cooldown to prevent redundant status RPC floods.
     */
    public void scheduleGhostOfflineAfterActivity() {
        if (!getUserConfig().isClientActivated()) {
            return;
        }
        if (!org.colgram.core.ColgramHookHandler.shouldStayOffline()) {
            return;
        }
        offlineSent = false;
        statusSettingState = 0;
        long nowMs = android.os.SystemClock.elapsedRealtime();
        long elapsedMs = colgramLastGhostOfflineAtMs > 0L ? Math.max(0L, nowMs - colgramLastGhostOfflineAtMs) : 5000L;
        long delayMs = Math.max(1200L, 5000L - elapsedMs);
        Utilities.stageQueue.cancelRunnable(colgramGhostOfflineRunnable);
        Utilities.stageQueue.postRunnable(colgramGhostOfflineRunnable, delayMs);
    }

    private void sendColgramGhostOfflineNow() {
        if (!getUserConfig().isClientActivated()) {
            return;
        }
        if (!org.colgram.core.ColgramHookHandler.shouldStayOffline()) {
            return;
        }
        if (statusRequest != 0) {
            return;
        }
        colgramLastGhostOfflineAtMs = android.os.SystemClock.elapsedRealtime();
        statusSettingState = 2;
        TL_account.updateStatus req = new TL_account.updateStatus();
        req.offline = true;
        statusRequest = getConnectionsManager().sendRequest(req, (response, error) -> {""",
        "MessagesController.java coalesce scheduleGhostOfflineAfterActivity to single >=5s debounced updateStatus",
    )

    # 6. ConnectionsManager.java: sanitize device_token in init/setRegId, enforce version/installer hygiene,
    #    stop dropping updateDeviceLocked unless max-anonymity, and replace legacy iOS 10 DoH fallback UAs (AD-01/AD-11).
    conn_mgr = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet", "ConnectionsManager.java")
    if os.path.exists(conn_mgr):
        with open(conn_mgr, "r", encoding="utf-8", errors="ignore") as f:
            cm_norm = f.read().replace("\r\n", "\n")
    else:
        cm_norm = ""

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

        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();""",
        ],
        """        if (packageId == null) {
            packageId = "";
        }

        regId = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(regId);
        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);
        appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            packageId = "org.telegram.messenger";
            if (!enablePushConnection) {
                regId = "";
            }
            cFingerprint = "";
            timezoneOffset = 0;
        }
        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();""",
        "ConnectionsManager.java sanitize device token, app/system version, and omit fake installer in init",
    )

    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """        if (TextUtils.isEmpty(pushString)) {
            String tag = type == PushListenerController.PUSH_TYPE_FIREBASE ? "FIREBASE" : "HUAWEI";
            pushString = SharedConfig.pushStringStatus = "__" + tag + "_GENERATING_SINCE_" + getInstance(0).getCurrentTime() + "__";
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            native_setRegId(a, pushString);
        }"""
        ],
        """        if (TextUtils.isEmpty(pushString)) {
            String tag = type == PushListenerController.PUSH_TYPE_FIREBASE ? "FIREBASE" : "HUAWEI";
            pushString = SharedConfig.pushStringStatus = "__" + tag + "_GENERATING_SINCE_" + getInstance(0).getCurrentTime() + "__";
        }
        pushString = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(pushString);
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            native_setRegId(a, pushString);
        }""",
        "ConnectionsManager.java sanitize pushString in setRegId",
    )

    if "colgramShouldDropFirewallRequest" in cm_norm:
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
        )

    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """                httpConnection.addRequestProperty("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 10_0 like Mac OS X) AppleWebKit/602.1.38 (KHTML, like Gecko) Version/10.0 Mobile/14A5297c Safari/602.1");
                httpConnection.addRequestProperty("Host", "dns.google.com");"""
        ],
        """                httpConnection.addRequestProperty("User-Agent", org.colgram.core.ColgramSessionHygiene.getStableAndroidWebUa());
                httpConnection.addRequestProperty("Host", "dns.google.com");""",
        "ConnectionsManager.java replace iOS 10 DoH fallback UA in ResolveHostByNameTask",
    )
    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """                        conn.addRequestProperty("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 10_0 like Mac OS X) AppleWebKit/602.1.38 (KHTML, like Gecko) Version/10.0 Mobile/14A5297c Safari/602.1");
                        return conn;"""
        ],
        """                        conn.addRequestProperty("User-Agent", org.colgram.core.ColgramSessionHygiene.getStableAndroidWebUa());
                        return conn;""",
        "ConnectionsManager.java replace iOS 10 DoH fallback UA in GoogleDnsLoadTask",
    )

"""Workstream A Telegram-Src session hygiene & anti-detect patches (AD-01..AD-11)."""
from __future__ import annotations

import os
import re


def _patch_eol_variants(eol_patch_fn, filepath: str, anchors: list[str], replacement: str, desc: str, superseded_marker: str = "") -> None:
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


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    """Apply all Workstream A anti-detect & session hygiene patches cleanly and 2-pass idempotently."""
    # 1. ConnectionsManager.cpp: NEVER serialize loopback TL_inputClientProxy (127.0.0.1 / ::1 / localhost) (AD-04).
    # Telegram 13.5.0+ replaced the C++ socket engine with Rust mtproto-engine (ConnectionsManagerEngine.cpp),
    # and Colgram ships the prebuilt official native .so bundle (externalNativeBuild stripped).
    conn_cpp = os.path.join(repo_path, "TMessagesProj", "jni", "tgnet", "ConnectionsManager.cpp")
    cpp_rust_only = os.path.isfile(os.path.join(repo_path, "TMessagesProj", "jni", "tgnet", "ConnectionsManagerEngine.cpp"))
    if not cpp_rust_only:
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

    # 1b. ConnectionsManager.h, ConnectionsManager.cpp, TgNetWrapper.cpp: live native setDeviceIdentity reload (CG14).
    conn_h = os.path.join(repo_path, "TMessagesProj", "jni", "tgnet", "ConnectionsManager.h")
    _patch_eol_variants(
        eol_patch_fn,
        conn_h,
        [
            """    void setLangCode(std::string langCode);
    void setRegId(std::string regId);
    void setSystemLangCode(std::string langCode);"""
        ],
        """    void setLangCode(std::string langCode);
    void setRegId(std::string regId);
    void setSystemLangCode(std::string langCode);
    void setDeviceIdentity(std::string deviceModel, std::string systemVersion, int32_t performanceClass, uint32_t version);""",
        "ConnectionsManager.h declare setDeviceIdentity",
    )

    if not cpp_rust_only:
        _patch_eol_variants(
            eol_patch_fn,
            conn_cpp,
            [
                """void ConnectionsManager::setSystemLangCode(std::string langCode) {
    scheduleTask([&, langCode] {
        if (currentSystemLangCode == langCode) {
            return;
        }
        lastInitSystemLangcode = currentSystemLangCode = langCode;
        for (auto & datacenter : datacenters) {
            datacenter.second->resetInitVersion();
        }
        if (engineMode) {
            engineApplyEnvironment();
        }
        saveConfig();
        updateDcSettings(0, false, false);
    });
}""",
                """void ConnectionsManager::setSystemLangCode(std::string langCode) {
    scheduleTask([&, langCode] {
        if (currentSystemLangCode == langCode) {
            return;
        }
        lastInitSystemLangcode = currentSystemLangCode = langCode;
        for (auto & datacenter : datacenters) {
            datacenter.second->resetInitVersion();
        }
        saveConfig();
        updateDcSettings(0, false, false);
    });
}"""
            ],
            """void ConnectionsManager::setSystemLangCode(std::string langCode) {
    scheduleTask([&, langCode] {
        if (currentSystemLangCode == langCode) {
            return;
        }
        lastInitSystemLangcode = currentSystemLangCode = langCode;
        for (auto & datacenter : datacenters) {
            datacenter.second->resetInitVersion();
        }
        if (engineMode) {
            engineApplyEnvironment();
        }
        saveConfig();
        updateDcSettings(0, false, false);
    });
}

void ConnectionsManager::setDeviceIdentity(std::string deviceModel, std::string systemVersion, int32_t performanceClass, uint32_t version) {
    scheduleTask([&, deviceModel, systemVersion, performanceClass, version] {
        bool changed = currentDeviceModel != deviceModel
                || currentSystemVersion != systemVersion
                || currentPerformanceClass != performanceClass
                || (version != 0 && currentVersion != version);
        if (!changed) {
            return;
        }
        currentDeviceModel = deviceModel;
        currentSystemVersion = systemVersion;
        currentPerformanceClass = performanceClass;
        if (version != 0) {
            currentVersion = version;
        }
        for (auto & datacenter : datacenters) {
            datacenter.second->resetInitVersion();
        }
        if (engineMode) {
            engineApplyEnvironment();
        }
        saveConfig();
        updateDcSettings(0, false, false);
    });
}""",
            "ConnectionsManager.cpp implement setDeviceIdentity live reload",
            superseded_marker="void ConnectionsManager::setDeviceIdentity(",
        )

    tgnet_wrapper = os.path.join(repo_path, "TMessagesProj", "jni", "TgNetWrapper.cpp")
    _patch_eol_variants(
        eol_patch_fn,
        tgnet_wrapper,
        [
            """void setSystemLangCode(JNIEnv *env, jclass c, jint instanceNum, jstring langCode) {
    const char *langCodeStr = env->GetStringUTFChars(langCode, 0);

    ConnectionsManager::getInstance(instanceNum).setSystemLangCode(std::string(langCodeStr));

    if (langCodeStr != 0) {
        env->ReleaseStringUTFChars(langCode, langCodeStr);
    }
}"""
        ],
        """void setSystemLangCode(JNIEnv *env, jclass c, jint instanceNum, jstring langCode) {
    const char *langCodeStr = env->GetStringUTFChars(langCode, 0);

    ConnectionsManager::getInstance(instanceNum).setSystemLangCode(std::string(langCodeStr));

    if (langCodeStr != 0) {
        env->ReleaseStringUTFChars(langCode, langCodeStr);
    }
}

void setDeviceIdentity(JNIEnv *env, jclass c, jint instanceNum, jstring deviceModel, jstring systemVersion, jint performanceClass, jint version) {
    const char *deviceModelStr = deviceModel != nullptr ? env->GetStringUTFChars(deviceModel, 0) : nullptr;
    const char *systemVersionStr = systemVersion != nullptr ? env->GetStringUTFChars(systemVersion, 0) : nullptr;

    std::string model = deviceModelStr != nullptr ? std::string(deviceModelStr) : "";
    std::string sysVer = systemVersionStr != nullptr ? std::string(systemVersionStr) : "";
    ConnectionsManager::getInstance(instanceNum).setDeviceIdentity(model, sysVer, (int32_t) performanceClass, (uint32_t) version);

    if (deviceModelStr != nullptr) {
        env->ReleaseStringUTFChars(deviceModel, deviceModelStr);
    }
    if (systemVersionStr != nullptr) {
        env->ReleaseStringUTFChars(systemVersion, systemVersionStr);
    }
}""",
        "TgNetWrapper.cpp add null-guarded setDeviceIdentity JNI handler",
    )
    _patch_eol_variants(
        eol_patch_fn,
        tgnet_wrapper,
        [
            """        {"native_setSystemLangCode", "(ILjava/lang/String;)V", (void *) setSystemLangCode},"""
        ],
        """        {"native_setSystemLangCode", "(ILjava/lang/String;)V", (void *) setSystemLangCode},
        {"native_setDeviceIdentity", "(ILjava/lang/String;Ljava/lang/String;II)V", (void *) setDeviceIdentity},""",
        "TgNetWrapper.cpp register native_setDeviceIdentity",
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
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """        // AndroidUtilities must be initialized before FileLog
        final String helloWorld = AndroidUtilities.getHelloWorld();"""
        ],
        """        try {
            org.colgram.core.ColgramConfig.init(applicationContext != null ? applicationContext : this);
        } catch (Throwable ignored) {}

        // AndroidUtilities must be initialized before FileLog
        final String helloWorld = AndroidUtilities.getHelloWorld();""",
        "ApplicationLoader.java unconditional eager ColgramConfig.init outside LOGS_ENABLED",
        superseded_marker="ColgramNotificationPrefs.init(",
    )
    _patch_eol_variants(
        eol_patch_fn,
        app_loader,
        [
            """} catch (Exception e) {
                FileLog.e(e);
            }
            try {
                org.colgram.core.ColgramConfig.init(applicationContext != null ? applicationContext : this);
            } catch (Throwable ignored) {}
            if (org.colgram.core.ColgramConfig.isCloakEnabled()) {"""
        ],
        """} catch (Exception e) {
                FileLog.e(e);
            }
            if (org.colgram.core.ColgramConfig.isCloakEnabled()) {""",
        "ApplicationLoader.java remove duplicate ColgramConfig.init inside LOGS_ENABLED",
        superseded_marker="COLGRAM_CG86_NO_HW_FILELOG = 1",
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
        superseded_marker="// colgram-cg68-instant-ghost-restore",
    )

    # 6. ConnectionsManager.java: sanitize device_token in init/setRegId, enforce version/installer hygiene,
    #    stop dropping updateDeviceLocked unless max-anonymity, and replace legacy iOS 10 DoH fallback UAs (AD-01/AD-11).
    conn_mgr = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet", "ConnectionsManager.java")
    if os.path.exists(conn_mgr):
        with open(conn_mgr, "r", encoding="utf-8", errors="ignore") as f:
            cm_norm = f.read().replace("\r\n", "\n")
    else:
        cm_norm = ""

    _cm_sh_rust = (
        "        // Server config: the account's sessions run on the Rust MTProto engine (jni/tgnet/EngineHost.h).\n"
        "        // Read at each account's first init, so a change takes effect after a restart.\n"
        "        native_setRustEngine(currentAccount, false); // COLGRAM_CG72_DISABLE_RUST_MTPROTO = 1"
        if "native_setRustEngine(" in cm_norm
        else ""
    )
    _cm_sh_tail = (
        "        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();\n"
        + _cm_sh_rust
        if _cm_sh_rust
        else "        boolean effectivePush = enablePushConnection || org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();"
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

        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
        }
        // Server config: keep C++ MTProto engine active (Rust libtgrust.a bypasses C++ loopback/proxy/pacing hooks).
        native_setRustEngine(currentAccount, false); // COLGRAM_CG72_DISABLE_RUST_MTPROTO = 1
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
{_cm_sh_tail}""",
        "ConnectionsManager.java sanitize device token, app/system version, and omit fake installer in init",
        superseded_marker='            installer = "";\n            regId = "";',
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
        superseded_marker='if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {\n            pushString = "";',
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
            superseded_marker="// colgram-cg68-fw-ghost-online-drops",
        )

    if "class ResolveHostByNameTask" in cm_norm:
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

    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """            try {
                org.colgram.core.ColgramConfig.init(ApplicationLoader.applicationContext);
            } catch (Throwable ignored) {}
            if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
                systemLangCode = org.colgram.core.ColgramConfig.getSpoofLang();
                langCode = org.colgram.core.ColgramConfig.getSpoofLang();
                deviceModel = org.colgram.core.ColgramCloak.getEffectiveDeviceModel();
                systemVersion = org.colgram.core.ColgramCloak.getEffectiveSystemVersion();
            } else {
                systemLangCode = LocaleController.getSystemLocaleStringIso639().toLowerCase();
                langCode = LocaleController.getLocaleStringIso639().toLowerCase();
                deviceModel = Build.MANUFACTURER + " " + Build.MODEL;
                systemVersion = "SDK " + Build.VERSION.SDK_INT;
            }""",
            """            systemLangCode = LocaleController.getSystemLocaleStringIso639().toLowerCase();
            langCode = LocaleController.getLocaleStringIso639().toLowerCase();
            deviceModel = Build.MANUFACTURER + " " + Build.MODEL;
            systemVersion = "SDK " + Build.VERSION.SDK_INT;""",
        ],
        """            try {
                org.colgram.core.ColgramConfig.init(ApplicationLoader.applicationContext);
            } catch (Throwable ignored) {}
            systemLangCode = LocaleController.getSystemLocaleStringIso639().toLowerCase();
            langCode = LocaleController.getLocaleStringIso639().toLowerCase();
            if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
                deviceModel = org.colgram.core.ColgramCloak.getEffectiveDeviceModel();
                systemVersion = org.colgram.core.ColgramCloak.getEffectiveSystemVersion();
            } else {
                deviceModel = org.colgram.core.ColgramSessionHygiene.buildRealDeviceModel(Build.MANUFACTURER, Build.MODEL);
                systemVersion = "SDK " + Build.VERSION.SDK_INT;
            }""",
        "ConnectionsManager.java preserve real locale and build non-duplicated real device model",
    )

    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """    private static volatile String colgramLastWireDeviceModel = "";
    private static volatile String colgramLastWireSystemVersion = "";
    private static volatile String colgramLastWireAppVersion = "";
    private static volatile String colgramLastWireLangCode = "";
    private static volatile String colgramLastWireSystemLangCode = "";

    private static final ConnectionsManager[] Instance = new ConnectionsManager[UserConfig.MAX_ACCOUNT_COUNT];""",
            """    private static final ConnectionsManager[] Instance = new ConnectionsManager[UserConfig.MAX_ACCOUNT_COUNT];""",
        ],
        """    private static volatile String colgramLastWireDeviceModel = "";
    private static volatile String colgramLastWireSystemVersion = "";
    private static volatile String colgramLastWireAppVersion = "";
    private static volatile String colgramLastWireLangCode = "";
    private static volatile String colgramLastWireSystemLangCode = "";
    private static volatile boolean colgramDeviceIdentityRestartPending = false;

    private static final ConnectionsManager[] Instance = new ConnectionsManager[UserConfig.MAX_ACCOUNT_COUNT];""",
        "ConnectionsManager.java track live MTProto wire identity fields",
    )

    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """        int perfClass = org.colgram.core.ColgramConfig.isCloakEnabled()
                ? SharedConfig.PERFORMANCE_CLASS_HIGH
                : SharedConfig.measureDevicePerformanceClass();
        colgramLastWireDeviceModel = deviceModel != null ? deviceModel : "";
        colgramLastWireSystemVersion = systemVersion != null ? systemVersion : "";
        colgramLastWireAppVersion = appVersion != null ? appVersion : "";
        colgramLastWireLangCode = langCode != null ? langCode : "";
        colgramLastWireSystemLangCode = systemLangCode != null ? systemLangCode : "";
        native_init(currentAccount, version, layer, apiId, deviceModel, systemVersion, appVersion, langCode, systemLangCode, configPath, logPath, regId, cFingerprint, installer, packageId, timezoneOffset, userId, userPremium, effectivePush, ApplicationLoader.isNetworkOnline(), ApplicationLoader.getCurrentNetworkType(), perfClass);""",
            """        native_init(currentAccount, version, layer, apiId, deviceModel, systemVersion, appVersion, langCode, systemLangCode, configPath, logPath, regId, cFingerprint, installer, packageId, timezoneOffset, userId, userPremium, enablePushConnection, ApplicationLoader.isNetworkOnline(), ApplicationLoader.getCurrentNetworkType(), SharedConfig.measureDevicePerformanceClass());""",
            """        int perfClass = org.colgram.core.ColgramConfig.isCloakEnabled()
                ? SharedConfig.PERFORMANCE_CLASS_HIGH
                : SharedConfig.measureDevicePerformanceClass();
        native_init(currentAccount, version, layer, apiId, deviceModel, systemVersion, appVersion, langCode, systemLangCode, configPath, logPath, regId, cFingerprint, installer, packageId, timezoneOffset, userId, userPremium, effectivePush, ApplicationLoader.isNetworkOnline(), ApplicationLoader.getCurrentNetworkType(), perfClass);""",
        ],
        """        int perfClass = org.colgram.core.ColgramConfig.isCloakEnabled()
                ? SharedConfig.PERFORMANCE_CLASS_HIGH
                : SharedConfig.measureDevicePerformanceClass();
        colgramLastWireDeviceModel = deviceModel != null ? deviceModel : "";
        colgramLastWireSystemVersion = systemVersion != null ? systemVersion : "";
        colgramLastWireAppVersion = appVersion != null ? appVersion : "";
        colgramLastWireLangCode = langCode != null ? langCode : "";
        colgramLastWireSystemLangCode = systemLangCode != null ? systemLangCode : "";
        colgramDeviceIdentityRestartPending = false;
        native_init(currentAccount, version, layer, apiId, deviceModel, systemVersion, appVersion, langCode, systemLangCode, configPath, logPath, regId, cFingerprint, installer, packageId, timezoneOffset, userId, userPremium, effectivePush, ApplicationLoader.isNetworkOnline(), ApplicationLoader.getCurrentNetworkType(), perfClass);""",
        "ConnectionsManager.java record initial MTProto wire identity fields",
    )

    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """    public static void setSystemLangCode(String langCode) {
        langCode = langCode.replace('_', '-').toLowerCase();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            native_setSystemLangCode(a, langCode);
        }
    }

    public static void colgramReloadDeviceIdentity() {
        if (ColgramGuestProxyService.inProbeProcess()) return;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx != null) {
            try {
                org.colgram.core.ColgramConfig.init(ctx);
            } catch (Throwable ignored) {}
        }
        String deviceModel;
        String systemVersion;
        int perfClass;
        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            deviceModel = org.colgram.core.ColgramCloak.getEffectiveDeviceModel();
            systemVersion = org.colgram.core.ColgramCloak.getEffectiveSystemVersion();
            perfClass = SharedConfig.PERFORMANCE_CLASS_HIGH;
        } else {
            deviceModel = org.colgram.core.ColgramSessionHygiene.buildRealDeviceModel(Build.MANUFACTURER, Build.MODEL);
            systemVersion = "SDK " + Build.VERSION.SDK_INT;
            perfClass = SharedConfig.measureDevicePerformanceClass();
        }
        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);
        if (deviceModel == null || deviceModel.trim().isEmpty()) {
            deviceModel = "Android unknown";
        }
        String langCode = "";
        String systemLangCode = "";
        try {
            langCode = LocaleController.getLocaleStringIso639().toLowerCase();
            systemLangCode = LocaleController.getSystemLocaleStringIso639().toLowerCase();
        } catch (Throwable ignored) {}
        if (systemLangCode == null || systemLangCode.trim().isEmpty()) {
            systemLangCode = "en";
        }
        if (langCode == null || langCode.trim().isEmpty()) {
            langCode = systemLangCode;
        }
        String appVersion = colgramLastWireAppVersion;
        if (appVersion == null || appVersion.isEmpty()) {
            try {
                if (ctx != null) {
                    PackageInfo pInfo = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
                    appVersion = pInfo.versionName + " (" + pInfo.versionCode + ")";
                }
            } catch (Throwable ignored) {}
            appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);
        }
        colgramLastWireDeviceModel = deviceModel;
        colgramLastWireSystemVersion = systemVersion;
        if (appVersion != null && !appVersion.isEmpty()) {
            colgramLastWireAppVersion = appVersion;
        }
        colgramLastWireLangCode = langCode;
        colgramLastWireSystemLangCode = systemLangCode;

        int initVersion = SharedConfig.buildVersion() + Math.max(0, org.colgram.core.ColgramConfig.getCloakInitVersionBump());
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (Instance[a] != null) {
                try {
                    native_setDeviceIdentity(a, deviceModel, systemVersion, perfClass, initVersion);
                } catch (Throwable ignored) {}
            }
        }
    }

    public static String colgramGetLiveWireModel() {
        String v = colgramLastWireDeviceModel;
        if (v != null && !v.isEmpty()) return v;
        return org.colgram.core.ColgramConfig.isCloakEnabled()
                ? org.colgram.core.ColgramCloak.getEffectiveDeviceModel()
                : org.colgram.core.ColgramSessionHygiene.buildRealDeviceModel(Build.MANUFACTURER, Build.MODEL);
    }

    public static String colgramGetLiveWireSystemVersion() {
        String v = colgramLastWireSystemVersion;
        if (v != null && !v.isEmpty()) return v;
        return org.colgram.core.ColgramConfig.isCloakEnabled()
                ? org.colgram.core.ColgramCloak.getEffectiveSystemVersion()
                : ("SDK " + Build.VERSION.SDK_INT);
    }

    public static String colgramGetLiveWireAppVersion() {
        String v = colgramLastWireAppVersion;
        if (v != null && !v.isEmpty()) return v;
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                PackageInfo pInfo = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
                return org.colgram.core.ColgramSessionHygiene.formatWireAppVersion(pInfo.versionName, pInfo.versionCode);
            }
        } catch (Throwable ignored) {}
        return org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(BuildVars.BUILD_VERSION_STRING);
    }

    public static String colgramGetLiveWireLangCode() {
        String v = colgramLastWireLangCode;
        if (v != null && !v.isEmpty()) return v;
        try {
            String lc = LocaleController.getLocaleStringIso639().toLowerCase();
            if (lc != null && !lc.isEmpty()) return lc;
        } catch (Throwable ignored) {}
        return "en";
    }

    public static String colgramGetLiveWireIdentity() {
        return colgramGetLiveWireModel()
                + " · " + colgramGetLiveWireSystemVersion()
                + " · " + colgramGetLiveWireAppVersion()
                + " · " + colgramGetLiveWireLangCode();
    }

    public static String colgramGetLiveWireSummary(boolean ru) {
        boolean on = org.colgram.core.ColgramConfig.isCloakEnabled();
        String status = on ? (ru ? "Маскировка ВКЛ" : "Cloak ON") : (ru ? "Маскировка ВЫКЛ" : "Cloak OFF");
        return status + " · " + colgramGetLiveWireModel() + " · " + colgramGetLiveWireSystemVersion() + " · " + colgramGetLiveWireAppVersion();
    }""",
            """    public static void setSystemLangCode(String langCode) {
        langCode = langCode.replace('_', '-').toLowerCase();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            native_setSystemLangCode(a, langCode);
        }
    }""",
        ],
        """    public static void setSystemLangCode(String langCode) {
        langCode = langCode.replace('_', '-').toLowerCase();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            native_setSystemLangCode(a, langCode);
        }
    }

    public static boolean colgramReloadDeviceIdentity() {
        if (ColgramGuestProxyService.inProbeProcess()) return false;
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx != null) {
            try {
                org.colgram.core.ColgramConfig.init(ctx);
            } catch (Throwable ignored) {}
        }
        String deviceModel;
        String systemVersion;
        int perfClass;
        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            deviceModel = org.colgram.core.ColgramCloak.getEffectiveDeviceModel();
            systemVersion = org.colgram.core.ColgramCloak.getEffectiveSystemVersion();
            perfClass = SharedConfig.PERFORMANCE_CLASS_HIGH;
        } else {
            deviceModel = org.colgram.core.ColgramSessionHygiene.buildRealDeviceModel(Build.MANUFACTURER, Build.MODEL);
            systemVersion = "SDK " + Build.VERSION.SDK_INT;
            perfClass = SharedConfig.measureDevicePerformanceClass();
        }
        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);
        if (deviceModel == null || deviceModel.trim().isEmpty()) {
            deviceModel = "Android unknown";
        }
        String langCode = "";
        String systemLangCode = "";
        try {
            langCode = LocaleController.getLocaleStringIso639().toLowerCase();
            systemLangCode = LocaleController.getSystemLocaleStringIso639().toLowerCase();
        } catch (Throwable ignored) {}
        if (systemLangCode == null || systemLangCode.trim().isEmpty()) {
            systemLangCode = "en";
        }
        if (langCode == null || langCode.trim().isEmpty()) {
            langCode = systemLangCode;
        }
        String appVersion = colgramLastWireAppVersion;
        if (appVersion == null || appVersion.isEmpty()) {
            try {
                if (ctx != null) {
                    PackageInfo pInfo = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
                    appVersion = pInfo.versionName + " (" + pInfo.versionCode + ")";
                }
            } catch (Throwable ignored) {}
            appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);
        }

        int initVersion = SharedConfig.buildVersion() + Math.max(0, org.colgram.core.ColgramConfig.getCloakInitVersionBump());
        boolean hadAnyInstance = false;
        boolean allSucceeded = true;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (Instance[a] != null) {
                hadAnyInstance = true;
                try {
                    native_setDeviceIdentity(a, deviceModel, systemVersion, perfClass, initVersion);
                } catch (Throwable ignored) {
                    allSucceeded = false;
                }
            }
        }
        boolean appliedLive = !hadAnyInstance || allSucceeded;
        if (appliedLive) {
            colgramLastWireDeviceModel = deviceModel;
            colgramLastWireSystemVersion = systemVersion;
            if (appVersion != null && !appVersion.isEmpty()) {
                colgramLastWireAppVersion = appVersion;
            }
            colgramLastWireLangCode = langCode;
            colgramLastWireSystemLangCode = systemLangCode;
        }
        colgramDeviceIdentityRestartPending = !appliedLive;
        return appliedLive;
    }

    public static boolean colgramIsDeviceIdentityRestartPending() {
        return colgramDeviceIdentityRestartPending;
    }

    public static String colgramGetConfiguredWireModel() {
        String deviceModel = org.colgram.core.ColgramConfig.isCloakEnabled()
                ? org.colgram.core.ColgramCloak.getEffectiveDeviceModel()
                : org.colgram.core.ColgramSessionHygiene.buildRealDeviceModel(Build.MANUFACTURER, Build.MODEL);
        return (deviceModel == null || deviceModel.trim().isEmpty()) ? "Android unknown" : deviceModel;
    }

    public static String colgramGetConfiguredWireSystemVersion() {
        String sys = org.colgram.core.ColgramConfig.isCloakEnabled()
                ? org.colgram.core.ColgramCloak.getEffectiveSystemVersion()
                : ("SDK " + Build.VERSION.SDK_INT);
        return org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(sys);
    }

    public static String colgramGetLiveWireModel() {
        String v = colgramLastWireDeviceModel;
        if (v != null && !v.isEmpty()) return v;
        return colgramGetConfiguredWireModel();
    }

    public static String colgramGetLiveWireSystemVersion() {
        String v = colgramLastWireSystemVersion;
        if (v != null && !v.isEmpty()) return v;
        return colgramGetConfiguredWireSystemVersion();
    }

    public static String colgramGetLiveWireAppVersion() {
        String v = colgramLastWireAppVersion;
        if (v != null && !v.isEmpty()) return v;
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                PackageInfo pInfo = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
                return org.colgram.core.ColgramSessionHygiene.formatWireAppVersion(pInfo.versionName, pInfo.versionCode);
            }
        } catch (Throwable ignored) {}
        return org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(BuildVars.BUILD_VERSION_STRING);
    }

    public static String colgramGetLiveWireLangCode() {
        String v = colgramLastWireLangCode;
        if (v != null && !v.isEmpty()) return v;
        try {
            String lc = LocaleController.getLocaleStringIso639().toLowerCase();
            if (lc != null && !lc.isEmpty()) return lc;
        } catch (Throwable ignored) {}
        return "en";
    }

    public static String colgramGetLiveWireIdentity() {
        return colgramGetLiveWireModel()
                + " · " + colgramGetLiveWireSystemVersion()
                + " · " + colgramGetLiveWireAppVersion()
                + " · " + colgramGetLiveWireLangCode();
    }

    public static String colgramGetLiveWireSummary(boolean ru) {
        boolean on = org.colgram.core.ColgramConfig.isCloakEnabled();
        String status = on ? (ru ? "Маскировка ВКЛ" : "Cloak ON") : (ru ? "Маскировка ВЫКЛ" : "Cloak OFF");
        return status + " · " + colgramGetLiveWireModel() + " · " + colgramGetLiveWireSystemVersion() + " · " + colgramGetLiveWireAppVersion();
    }""",
        "ConnectionsManager.java add colgramReloadDeviceIdentity and live wire getters",
    )

    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """    public static native void native_setSystemLangCode(int currentAccount, String langCode);"""
        ],
        """    public static native void native_setSystemLangCode(int currentAccount, String langCode);
    public static native void native_setDeviceIdentity(int currentAccount, String deviceModel, String systemVersion, int performanceClass, int version);""",
        "ConnectionsManager.java declare native_setDeviceIdentity",
    )

    # 7. Fix duplicated manufacturer string in LoginActivity, PassportActivity, ProfileActivity, and SettingsActivity.
    login_act = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LoginActivity.java")
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                String deviceDesc = org.colgram.core.ColgramConfig.isCloakEnabled()
                        ? (org.colgram.core.ColgramCloak.getEffectiveManufacturer() + " " + org.colgram.core.ColgramCloak.getEffectiveDeviceModel())
                        : (Build.MANUFACTURER + Build.MODEL);"""
        ],
        """                String deviceDesc = org.colgram.core.ColgramConfig.isCloakEnabled()
                        ? org.colgram.core.ColgramCloak.getEffectiveDeviceModel()
                        : org.colgram.core.ColgramSessionHygiene.buildRealDeviceModel(Build.MANUFACTURER, Build.MODEL);""",
        "LoginActivity.java fix duplicated manufacturer in banned/invalid mailer",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                                        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
                                            body.append("Device: ").append(org.colgram.core.ColgramCloak.getEffectiveManufacturer()).append(" ").append(org.colgram.core.ColgramCloak.getEffectiveDeviceModel()).append("\\n");
                                            body.append("OS version: ").append(org.colgram.core.ColgramCloak.getEffectiveSystemVersion()).append("\\n");
                                        } else {
                                            body.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\\n");
                                            body.append("OS version: SDK ").append(android.os.Build.VERSION.SDK_INT).append("\\n");
                                        }"""
        ],
        """                                        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
                                            body.append("Device: ").append(org.colgram.core.ColgramCloak.getEffectiveDeviceModel()).append("\\n");
                                            body.append("OS version: ").append(org.colgram.core.ColgramCloak.getEffectiveSystemVersion()).append("\\n");
                                        } else {
                                            body.append("Device: ").append(org.colgram.core.ColgramSessionHygiene.buildRealDeviceModel(Build.MANUFACTURER, Build.MODEL)).append("\\n");
                                            body.append("OS version: SDK ").append(android.os.Build.VERSION.SDK_INT).append("\\n");
                                        }""",
        "LoginActivity.java fix duplicated manufacturer in registration issue mailer",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                            if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
                                body.append("Device: ").append(org.colgram.core.ColgramCloak.getEffectiveManufacturer()).append(" ").append(org.colgram.core.ColgramCloak.getEffectiveDeviceModel()).append("\\n");
                                body.append("OS version: ").append(org.colgram.core.ColgramCloak.getEffectiveSystemVersion()).append("\\n");
                            } else {
                                body.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\\n");
                                body.append("OS version: SDK ").append(android.os.Build.VERSION.SDK_INT).append("\\n");
                            }"""
        ],
        """                            if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
                                body.append("Device: ").append(org.colgram.core.ColgramCloak.getEffectiveDeviceModel()).append("\\n");
                                body.append("OS version: ").append(org.colgram.core.ColgramCloak.getEffectiveSystemVersion()).append("\\n");
                            } else {
                                body.append("Device: ").append(org.colgram.core.ColgramSessionHygiene.buildRealDeviceModel(Build.MANUFACTURER, Build.MODEL)).append("\\n");
                                body.append("OS version: SDK ").append(android.os.Build.VERSION.SDK_INT).append("\\n");
                            }""",
        "LoginActivity.java fix duplicated manufacturer in billing support mailer",
    )

    passport_act = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "PassportActivity.java")
    _patch_eol_variants(
        eol_patch_fn,
        passport_act,
        [
            """                        String deviceName = org.colgram.core.ColgramConfig.isCloakEnabled()
                                ? (org.colgram.core.ColgramCloak.getEffectiveManufacturer() + " " + org.colgram.core.ColgramCloak.getEffectiveDeviceModel())
                                : (Build.MANUFACTURER + Build.MODEL);"""
        ],
        """                        String deviceName = org.colgram.core.ColgramConfig.isCloakEnabled()
                                ? org.colgram.core.ColgramCloak.getEffectiveDeviceModel()
                                : org.colgram.core.ColgramSessionHygiene.buildRealDeviceModel(Build.MANUFACTURER, Build.MODEL);""",
        "PassportActivity.java fix duplicated manufacturer in support mailer",
    )

    profile_act = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ProfileActivity.java")
    _patch_eol_variants(
        eol_patch_fn,
        profile_act,
        [
            """                                if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
                                    info.append(org.colgram.core.ColgramCloak.getEffectiveManufacturer()).append(", ").append(org.colgram.core.ColgramCloak.getEffectiveDeviceModel()).append(" (").append(org.colgram.core.ColgramCloak.getEffectiveSystemVersion()).append(")\\n");
                                } else {"""
        ],
        """                                if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
                                    info.append(org.colgram.core.ColgramCloak.getEffectiveDeviceModel()).append(" (").append(org.colgram.core.ColgramCloak.getEffectiveSystemVersion()).append(")\\n");
                                } else {""",
        "ProfileActivity.java fix duplicated manufacturer in diagnostic string",
    )

    settings_act = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "SettingsActivity.java")
    if os.path.exists(settings_act):
        with open(settings_act, "r", encoding="utf-8", errors="ignore") as f:
            sa_norm = f.read().replace("\r\n", "\n")
        if "ColgramCloak.getEffectiveManufacturer()" in sa_norm:
            _patch_eol_variants(
                eol_patch_fn,
                settings_act,
                [
                    """                if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
                    info.append(org.colgram.core.ColgramCloak.getEffectiveManufacturer()).append(", ").append(org.colgram.core.ColgramCloak.getEffectiveDeviceModel()).append(" (").append(org.colgram.core.ColgramCloak.getEffectiveSystemVersion()).append(")\\n");
                } else {"""
                ],
                """                if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
                    info.append(org.colgram.core.ColgramCloak.getEffectiveDeviceModel()).append(" (").append(org.colgram.core.ColgramCloak.getEffectiveSystemVersion()).append(")\\n");
                } else {""",
                "SettingsActivity.java fix duplicated manufacturer in diagnostic string",
            )

    # 8. Pre-login Device Cloak trigger pill in IntroActivity & LoginActivity (CG14).
    intro_act = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "IntroActivity.java")
    _patch_eol_variants(
        eol_patch_fn,
        intro_act,
        [
            """    private android.widget.ImageView colgramNetworkButton;"""
        ],
        """    private android.widget.ImageView colgramNetworkButton;
    private android.widget.LinearLayout colgramCloakButton;
    private android.widget.ImageView colgramCloakIcon;
    private TextView colgramCloakLabel;""",
        "IntroActivity.java declare colgramCloakButton fields",
    )
    _patch_eol_variants(
        eol_patch_fn,
        intro_act,
        [
            """                if (colgramNetworkButton != null) {
                    int bw = Math.max(pillH, colgramNetworkButton.getMeasuredWidth());
                    colgramNetworkButton.layout(padH, barTop, padH + bw, barTop + pillH);
                }
                int themeW = Math.max(pillH, themeFrameLayout.getMeasuredWidth());
                int themeLeft = w - padH - themeW;
                themeFrameLayout.layout(themeLeft, barTop, themeLeft + themeW, barTop + pillH);

                if (langBadge != null) {
                    int lw = langBadge.getMeasuredWidth();
                    int langRight = themeLeft - dp(10);
                    langBadge.layout(langRight - lw, barTop, langRight, barTop + pillH);
                }"""
        ],
        """                int cloakLeft = padH;
                if (colgramNetworkButton != null) {
                    int bw = Math.max(pillH, colgramNetworkButton.getMeasuredWidth());
                    colgramNetworkButton.layout(padH, barTop, padH + bw, barTop + pillH);
                    cloakLeft = padH + bw + dp(8);
                }
                int themeW = Math.max(pillH, themeFrameLayout.getMeasuredWidth());
                int themeLeft = w - padH - themeW;
                themeFrameLayout.layout(themeLeft, barTop, themeLeft + themeW, barTop + pillH);

                int rightBound = themeLeft;
                if (langBadge != null) {
                    int lw = langBadge.getMeasuredWidth();
                    int langRight = themeLeft - dp(10);
                    rightBound = langRight - lw;
                    langBadge.layout(rightBound, barTop, langRight, barTop + pillH);
                }
                if (colgramCloakButton != null) {
                    int maxCloakW = Math.max(0, rightBound - cloakLeft - dp(8));
                    int cw = Math.min(maxCloakW, colgramCloakButton.getMeasuredWidth());
                    if (cw > 0) {
                        colgramCloakButton.layout(cloakLeft, barTop, cloakLeft + cw, barTop + pillH);
                    }
                }""",
        "IntroActivity.java lay out colgramCloakButton cleanly beside shield pill",
    )
    _patch_eol_variants(
        eol_patch_fn,
        intro_act,
        [
            """        frameContainerView.addView(colgramNetworkButton, LayoutHelper.createFrame(40, 40, Gravity.TOP | Gravity.LEFT));"""
        ],
        """        frameContainerView.addView(colgramNetworkButton, LayoutHelper.createFrame(40, 40, Gravity.TOP | Gravity.LEFT));

        colgramCloakButton = new android.widget.LinearLayout(context);
        colgramCloakButton.setTag("colgram_prelogin_cloak");
        colgramCloakButton.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        colgramCloakButton.setGravity(Gravity.CENTER_VERTICAL);
        colgramCloakButton.setPadding(dp(10), 0, dp(11), 0);
        colgramCloakIcon = new android.widget.ImageView(context);
        colgramCloakIcon.setImageResource(R.drawable.msg_secret);
        colgramCloakIcon.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        colgramCloakButton.addView(colgramCloakIcon, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));
        colgramCloakLabel = new TextView(context);
        colgramCloakLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        colgramCloakLabel.setTypeface(AndroidUtilities.bold());
        colgramCloakLabel.setSingleLine(true);
        colgramCloakLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        colgramCloakLabel.setMaxWidth(dp(124));
        colgramCloakButton.addView(colgramCloakLabel, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        ColgramMenuChrome.attachSpringPress(colgramCloakButton);
        colgramCloakButton.setOnClickListener(v -> ColgramPreLoginCloakSheet.show(this, this::colgramUpdateCloakBadge));
        colgramCloakButton.setOnLongClickListener(v -> {
            ColgramPreLoginCloakSheet.show(this, this::colgramUpdateCloakBadge);
            return true;
        });
        frameContainerView.addView(colgramCloakButton, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 40, Gravity.TOP | Gravity.LEFT));
        colgramUpdateCloakBadge();""",
        "IntroActivity.java mount pre-login Device Cloak trigger pill",
    )
    _patch_eol_variants(
        eol_patch_fn,
        intro_act,
        [
            """                frameContainerView.requestLayout();
            }
        });

        frameContainerView.addView(themeFrameLayout, LayoutHelper.createFrame(40, 40, Gravity.TOP | Gravity.RIGHT));"""
        ],
        """                frameContainerView.requestLayout();
                colgramUpdateCloakBadge();
            }
        });

        frameContainerView.addView(themeFrameLayout, LayoutHelper.createFrame(40, 40, Gravity.TOP | Gravity.RIGHT));""",
        "IntroActivity.java refresh cloak badge on language toggle",
    )
    _patch_eol_variants(
        eol_patch_fn,
        intro_act,
        [
            """        // Colgram: re-arm the Start Messaging button. Without this, returning to the intro"""
        ],
        """        colgramUpdateCloakBadge();
        // Colgram: re-arm the Start Messaging button. Without this, returning to the intro""",
        "IntroActivity.java refresh cloak badge in onResume",
    )
    _patch_eol_variants(
        eol_patch_fn,
        intro_act,
        [
            """        if (colgramNetworkButton != null) {
            colgramNetworkButton.setColorFilter(pal.textPrimary, PorterDuff.Mode.SRC_IN);
            ColgramMenuChrome.attachTactileFeedback(colgramNetworkButton, 20, pal.cardSurface, pal.borderSubtle, ripple);
        }"""
        ],
        """        if (colgramNetworkButton != null) {
            colgramNetworkButton.setColorFilter(pal.textPrimary, PorterDuff.Mode.SRC_IN);
            ColgramMenuChrome.attachTactileFeedback(colgramNetworkButton, 20, pal.cardSurface, pal.borderSubtle, ripple);
        }
        colgramUpdateCloakBadge();""",
        "IntroActivity.java theme cloak badge in updateColors",
    )
    _patch_eol_variants(
        eol_patch_fn,
        intro_act,
        [
            """    @Override
    public int getNavigationBarColor() {"""
        ],
        """    private void colgramUpdateCloakBadge() {
        if (colgramCloakButton == null || colgramCloakLabel == null) return;
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        int ripple = pal.dark ? 0x26FFFFFF : 0x160F172A;
        boolean on = org.colgram.core.ColgramConfig.isCloakEnabled();
        String model = ConnectionsManager.colgramGetLiveWireModel();
        boolean ru = LocaleController.getInstance().getCurrentLocaleInfo() != null
                && "ru".equalsIgnoreCase(LocaleController.getInstance().getCurrentLocaleInfo().shortName);
        String shortModel = model
                .replace("Google ", "")
                .replace("samsung ", "")
                .replace("Xiaomi ", "")
                .replace("OnePlus ", "")
                .replace("Nothing ", "")
                .replace("Sony ", "");
        if (android.text.TextUtils.isEmpty(shortModel)) {
            shortModel = model;
        }
        colgramCloakLabel.setText(on ? shortModel : (ru ? "Без маски" : "Cloak OFF"));
        int accent = on ? pal.semanticEmerald : pal.semanticAmber;
        if (colgramCloakIcon != null) {
            colgramCloakIcon.setColorFilter(accent, PorterDuff.Mode.SRC_IN);
        }
        colgramCloakLabel.setTextColor(pal.textPrimary);
        colgramCloakButton.setContentDescription((ru ? "Маскировка: " : "Device Cloak: ") + model);
        ColgramMenuChrome.attachTactileFeedback(colgramCloakButton, 20, pal.cardSurface, pal.borderSubtle, ripple);
        colgramCloakButton.requestLayout();
    }

    @Override
    public int getNavigationBarColor() {""",
        "IntroActivity.java add colgramUpdateCloakBadge helper",
    )

    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """    private ImageView proxyButtonView;
    private ProxyDrawable proxyDrawable;"""
        ],
        """    private ImageView proxyButtonView;
    private ProxyDrawable proxyDrawable;
    private LinearLayout colgramCloakButton;
    private ImageView colgramCloakIcon;
    private TextView colgramCloakLabel;""",
        "LoginActivity.java declare colgramCloakButton fields",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """                marginLayoutParams = (MarginLayoutParams) proxyButtonView.getLayoutParams();
                marginLayoutParams.topMargin = barTop;"""
        ],
        """                marginLayoutParams = (MarginLayoutParams) proxyButtonView.getLayoutParams();
                marginLayoutParams.topMargin = barTop;
                if (colgramCloakButton != null) {
                    ((MarginLayoutParams) colgramCloakButton.getLayoutParams()).topMargin = barTop;
                }""",
        "LoginActivity.java position colgramCloakButton below status bar",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        sizeNotifierFrameLayout.addView(proxyButtonView, LayoutHelper.createFrame(40, 40, Gravity.RIGHT | Gravity.TOP, 16, 12, 16, 8));
        updateProxyButton(false, true);"""
        ],
        """        sizeNotifierFrameLayout.addView(proxyButtonView, LayoutHelper.createFrame(40, 40, Gravity.RIGHT | Gravity.TOP, 16, 12, 16, 8));
        colgramCloakButton = new LinearLayout(context);
        colgramCloakButton.setTag("colgram_prelogin_cloak");
        colgramCloakButton.setOrientation(LinearLayout.HORIZONTAL);
        colgramCloakButton.setGravity(Gravity.CENTER_VERTICAL);
        colgramCloakButton.setPadding(dp(10), 0, dp(11), 0);
        colgramCloakIcon = new ImageView(context);
        colgramCloakIcon.setImageResource(R.drawable.msg_secret);
        colgramCloakIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        colgramCloakButton.addView(colgramCloakIcon, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));
        colgramCloakLabel = new TextView(context);
        colgramCloakLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        colgramCloakLabel.setTypeface(AndroidUtilities.bold());
        colgramCloakLabel.setSingleLine(true);
        colgramCloakLabel.setEllipsize(TextUtils.TruncateAt.END);
        colgramCloakLabel.setMaxWidth(dp(140));
        colgramCloakButton.addView(colgramCloakLabel, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        ColgramMenuChrome.attachSpringPress(colgramCloakButton);
        colgramCloakButton.setOnClickListener(v -> ColgramPreLoginCloakSheet.show(this, this::colgramUpdateCloakBadge));
        colgramCloakButton.setOnLongClickListener(v -> {
            ColgramPreLoginCloakSheet.show(this, this::colgramUpdateCloakBadge);
            return true;
        });
        sizeNotifierFrameLayout.addView(colgramCloakButton, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 40, Gravity.RIGHT | Gravity.TOP, 64, 12, 64, 8));
        colgramUpdateCloakBadge();
        updateProxyButton(false, true);""",
        "LoginActivity.java mount pre-login Device Cloak trigger pill",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        if (pal.textPrimary != proxyDrawableColor || proxyDrawable.getColorFilter() == null) {
            proxyDrawable.setColorFilter(new PorterDuffColorFilter(pal.textPrimary, PorterDuff.Mode.SRC_IN));
            proxyDrawableColor = pal.textPrimary;
        }
        ColgramMenuChrome.attachTactileFeedback(proxyButtonView, 20, pal.cardSurface, pal.borderSubtle, ripple);""",
            """        proxyDrawable.setColorFilter(new PorterDuffColorFilter(pal.textPrimary, PorterDuff.Mode.SRC_IN));
        ColgramMenuChrome.attachTactileFeedback(proxyButtonView, 20, pal.cardSurface, pal.borderSubtle, ripple);"""
        ],
        """        if (pal.textPrimary != proxyDrawableColor || proxyDrawable.getColorFilter() == null) {
            proxyDrawable.setColorFilter(new PorterDuffColorFilter(pal.textPrimary, PorterDuff.Mode.SRC_IN));
            proxyDrawableColor = pal.textPrimary;
        }
        ColgramMenuChrome.attachTactileFeedback(proxyButtonView, 20, pal.cardSurface, pal.borderSubtle, ripple);
        colgramUpdateCloakBadge();""",
        "LoginActivity.java theme cloak badge in updateColors",
        superseded_marker="ColgramMenuChrome.attachTactileFeedback(proxyButtonView, 20, pal.cardSurface, pal.borderSubtle, ripple);\n        colgramUpdateCloakBadge();",
    )
    _patch_eol_variants(
        eol_patch_fn,
        login_act,
        [
            """        proxyButtonView.setVisibility(View.VISIBLE);
        proxyButtonView.setAlpha(1f);
    }"""
        ],
        """        proxyButtonView.setVisibility(View.VISIBLE);
        proxyButtonView.setAlpha(1f);
        colgramUpdateCloakBadge();
    }

    private void colgramUpdateCloakBadge() {
        if (colgramCloakButton == null || colgramCloakLabel == null) return;
        if (emailChangeSkipButton != null) {
            colgramCloakButton.setVisibility(View.GONE);
            return;
        }
        colgramCloakButton.setVisibility(View.VISIBLE);
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        int ripple = pal.dark ? 0x26FFFFFF : 0x160F172A;
        boolean on = org.colgram.core.ColgramConfig.isCloakEnabled();
        String model = ConnectionsManager.colgramGetLiveWireModel();
        boolean ru = LocaleController.getInstance().getCurrentLocaleInfo() != null
                && "ru".equalsIgnoreCase(LocaleController.getInstance().getCurrentLocaleInfo().shortName);
        String shortModel = model
                .replace("Google ", "")
                .replace("samsung ", "")
                .replace("Xiaomi ", "")
                .replace("OnePlus ", "")
                .replace("Nothing ", "")
                .replace("Sony ", "");
        if (TextUtils.isEmpty(shortModel)) {
            shortModel = model;
        }
        colgramCloakLabel.setText(on ? shortModel : (ru ? "Без маски" : "Cloak OFF"));
        int accent = on ? pal.semanticEmerald : pal.semanticAmber;
        if (colgramCloakIcon != null) {
            colgramCloakIcon.setColorFilter(accent, PorterDuff.Mode.SRC_IN);
        }
        colgramCloakLabel.setTextColor(pal.textPrimary);
        colgramCloakButton.setContentDescription((ru ? "Маскировка: " : "Device Cloak: ") + model);
        ColgramMenuChrome.attachTactileFeedback(colgramCloakButton, 20, pal.cardSurface, pal.borderSubtle, ripple);
        colgramCloakButton.requestLayout();
    }""",
        "LoginActivity.java add colgramUpdateCloakBadge helper",
    )

package org.colgram.core;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ColgramSessionHygiene — Pure-Java central anti-anomaly & session hygiene policy engine.
 *
 * Enforces wire-level identity coherence on MTProto initConnection, eliminates loopback
 * TL_inputClientProxy leaks, enforces single-egress consistency with hysteresis across DCs,
 * isolates Bot API tokens from untrusted public relays/query-strings/logs, paces read-receipt
 * RPCs, and builds one stable process-wide Android WebView/WebSocket User-Agent.
 *
 * Kept free of Android framework hard dependencies so every invariant executes directly on host JVM.
 */
public final class ColgramSessionHygiene {

    public static final long EGRESS_SWITCH_HYSTERESIS_MS = 60_000L;
    public static final long READ_RECEIPT_PACING_MS = 2_000L;
    public static final String DEFAULT_SAFE_SDK_VERSION = "SDK 34";
    public static final String UPSTREAM_FIREBASE_DISABLED = "__FIREBASE_DISABLED__";
    public static final String UPSTREAM_FIREBASE_FAILED = "__FIREBASE_FAILED__";

    private static final Pattern COLGRAM_SUFFIX_PATTERN = Pattern.compile("-colgram[^\\s(]*");
    private static final Pattern SDK_INT_PATTERN = Pattern.compile("\\bSDK\\s*(\\d+)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ANDROID_VER_PATTERN = Pattern.compile("\\bAndroid\\s*(\\d+)(?:\\.\\d+)*\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern BOT_TOKEN_PATTERN = Pattern.compile("(?i)(bot)?(\\d{6,14}):([A-Za-z0-9_-]{16,})");
    private static final Pattern BUILD_CODE_SUFFIX_PATTERN = Pattern.compile("\\s+\\((\\d+)\\)(?:\\s+(?:p?beta))?$");

    public enum EgressMode {
        LOCAL_DIRECT_OR_WSS,
        PINNED_L3_RELAY,
        USER_PROXY,
        WARP_VPN
    }

    public static final class ConnectionIdentity {
        public final String deviceModel;
        public final String systemVersion;
        public final String appVersion;
        public final String langCode;
        public final String systemLangCode;
        public final String installer;
        public final String packageId;
        public final String certFingerprint;
        public final String deviceToken;
        public final int timezoneOffset;
        public final int perfClass;

        public ConnectionIdentity(
                String deviceModel,
                String systemVersion,
                String appVersion,
                String langCode,
                String systemLangCode,
                String installer,
                String packageId,
                String certFingerprint,
                String deviceToken,
                int timezoneOffset,
                int perfClass) {
            this.deviceModel = deviceModel;
            this.systemVersion = systemVersion;
            this.appVersion = appVersion;
            this.langCode = langCode;
            this.systemLangCode = systemLangCode;
            this.installer = installer;
            this.packageId = packageId;
            this.certFingerprint = certFingerprint;
            this.deviceToken = deviceToken;
            this.timezoneOffset = timezoneOffset;
            this.perfClass = perfClass;
        }

        /** Verifies core wire coherence invariants for MTProto initConnection. */
        public boolean isValidWireIdentity() {
            if (systemVersion == null || !systemVersion.matches("^SDK \\d+$")) {
                return false;
            }
            if (appVersion == null || appVersion.contains("-colgram")) {
                return false;
            }
            if (UPSTREAM_FIREBASE_DISABLED.equals(deviceToken)) {
                return false;
            }
            if ("com.android.vending".equals(installer) && !"org.telegram.messenger".equals(packageId)) {
                return false;
            }
            return deviceModel != null && !deviceModel.trim().isEmpty()
                    && langCode != null && !langCode.trim().isEmpty()
                    && systemLangCode != null && !systemLangCode.trim().isEmpty();
        }
    }

    private static final ConcurrentHashMap<Integer, Long> lastReadReceiptRpcAtMs = new ConcurrentHashMap<>();
    private static volatile EgressMode activeEgressMode = EgressMode.LOCAL_DIRECT_OR_WSS;
    private static volatile String activeEgressLabel = "local";
    private static volatile long egressEnteredAtMs = 0L;
    private static volatile String cachedStableAndroidWebUa = null;

    private ColgramSessionHygiene() {}

    /**
     * Strips only the "-colgram.*" tag from an app version string while preserving any trailing
     * "(versionCode)" and beta markers (e.g. "12.10.6-colgram.ci195 (71129)" -> "12.10.6 (71129)").
     */
    public static String stripColgramVersionPreservingBuild(String version) {
        if (version == null) return "";
        String trimmed = version.trim();
        if (trimmed.isEmpty()) return "";
        String stripped = COLGRAM_SUFFIX_PATTERN.matcher(trimmed).replaceAll("");
        return stripped.replaceAll("\\s{2,}", " ").trim();
    }

    /** Formats app_version consistently as "<versionName> (<versionCode>)" without any -colgram tag. */
    public static String formatWireAppVersion(String versionName, int versionCode) {
        String clean = stripColgramVersionPreservingBuild(versionName);
        if (clean.isEmpty()) {
            clean = "12.10.6";
        }
        if (versionCode > 0 && !BUILD_CODE_SUFFIX_PATTERN.matcher(clean).find()) {
            clean = clean + " (" + versionCode + ")";
        }
        return clean;
    }

    /**
     * Normalizes system_version strictly to upstream Telegram Android format ("SDK <N>"),
     * never emitting non-official suffixes like "SDK 34 (Android 14)".
     */
    public static String normalizeAndroidSystemVersion(String sysVersion) {
        if (sysVersion == null || sysVersion.trim().isEmpty()) {
            return DEFAULT_SAFE_SDK_VERSION;
        }
        String trimmed = sysVersion.trim();
        Matcher sdkMatch = SDK_INT_PATTERN.matcher(trimmed);
        if (sdkMatch.find()) {
            return "SDK " + sdkMatch.group(1);
        }
        Matcher androidMatch = ANDROID_VER_PATTERN.matcher(trimmed);
        if (androidMatch.find()) {
            int rel;
            try {
                rel = Integer.parseInt(androidMatch.group(1));
            } catch (NumberFormatException ignored) {
                rel = 14;
            }
            return "SDK " + androidReleaseToSdk(rel);
        }
        return DEFAULT_SAFE_SDK_VERSION;
    }

    public static int androidReleaseToSdk(int releaseMajor) {
        switch (releaseMajor) {
            case 16: return 36;
            case 15: return 35;
            case 14: return 34;
            case 13: return 33;
            case 12: return 31;
            case 11: return 30;
            case 10: return 29;
            case 9: return 28;
            case 8: return 26;
            default: return releaseMajor >= 20 ? releaseMajor : 34;
        }
    }

    public static int sdkToAndroidRelease(int sdkInt) {
        if (sdkInt >= 36) return 16;
        if (sdkInt == 35) return 15;
        if (sdkInt == 34) return 14;
        if (sdkInt == 33) return 13;
        if (sdkInt == 31 || sdkInt == 32) return 12;
        if (sdkInt == 30) return 11;
        if (sdkInt == 29) return 10;
        if (sdkInt == 28) return 9;
        if (sdkInt >= 26) return 8;
        return 14;
    }

    /** Builds Build.MANUFACTURER + " " + Build.MODEL cleanly without duplicating manufacturer prefix. */
    public static String buildRealDeviceModel(String manufacturer, String model) {
        String mfg = manufacturer == null ? "" : manufacturer.trim();
        String mdl = model == null ? "" : model.trim();
        if (mdl.isEmpty()) {
            return mfg.isEmpty() ? "Android unknown" : mfg;
        }
        if (mfg.isEmpty()) {
            return mdl;
        }
        if (mdl.toLowerCase(Locale.US).startsWith(mfg.toLowerCase(Locale.US) + " ")) {
            return mdl;
        }
        return mfg + " " + mdl;
    }

    /** Replaces custom fork push status tokens with upstream-standard tokens or omits when disabled. */
    public static String sanitizeDeviceToken(String regId) {
        return sanitizeDeviceToken(regId, false, true);
    }

    /** Replaces custom fork push status tokens with upstream-standard tokens or omits when disabled. */
    public static String sanitizeDeviceToken(String regId, boolean maxAnonymity, boolean enablePushConnection) {
        if (maxAnonymity && !enablePushConnection) {
            return "";
        }
        if (regId == null) {
            return "";
        }
        String trimmed = regId.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (UPSTREAM_FIREBASE_DISABLED.equals(trimmed)) {
            return UPSTREAM_FIREBASE_FAILED;
        }
        return trimmed;
    }

    /**
     * Never fabricates "com.android.vending" for standalone or non-Play packages.
     */
    public static String resolveInstaller(
            String realInstaller,
            boolean maxAnonymity,
            String packageId,
            boolean isStandaloneBuild) {
        String cleanReal = realInstaller == null ? "" : realInstaller.trim();
        if (isStandaloneBuild || !"org.telegram.messenger".equals(packageId)) {
            if ("com.android.vending".equals(cleanReal) && isStandaloneBuild) {
                return "";
            }
            return cleanReal;
        }
        if (maxAnonymity && cleanReal.isEmpty()) {
            return "";
        }
        return cleanReal;
    }

    /**
     * Resolves coherent wire identity parameters for MTProto native_init / initConnection.
     */
    public static ConnectionIdentity resolveConnectionIdentity(
            boolean cloakEnabled,
            boolean maxAnonymity,
            String realModel,
            String realSysVersion,
            String realAppVersion,
            String realLangCode,
            String realSystemLangCode,
            String realInstaller,
            String realPackageId,
            String realCertFingerprint,
            String realDeviceToken,
            int realTimezoneOffset,
            int realPerfClass,
            boolean enablePushConnection,
            boolean isStandaloneBuild,
            String spoofModel,
            String spoofSysVersion,
            String spoofLang,
            int highPerfClass) {

        String cleanAppVer = stripColgramVersionPreservingBuild(realAppVersion);
        if (cleanAppVer.isEmpty()) {
            cleanAppVer = "12.10.6";
        }

        String effectiveModel = cloakEnabled && spoofModel != null && !spoofModel.trim().isEmpty()
                ? spoofModel.trim()
                : (realModel == null || realModel.trim().isEmpty() ? "Android unknown" : realModel.trim());

        String effectiveSysVer = normalizeAndroidSystemVersion(
                cloakEnabled && spoofSysVersion != null && !spoofSysVersion.trim().isEmpty()
                        ? spoofSysVersion
                        : realSysVersion);

        String cleanRealLang = (realLangCode == null || realLangCode.trim().isEmpty()) ? "en" : realLangCode.trim();
        String cleanRealSysLang = (realSystemLangCode == null || realSystemLangCode.trim().isEmpty())
                ? cleanRealLang : realSystemLangCode.trim();

        // Never override real user/system locale under normal Device Cloak: forcing "en"
        // against Russian tz_offset, phone country, and UI language triggers anti-fraud drift.
        String effectiveLang = cleanRealLang;
        String effectiveSysLang = cleanRealSysLang;

        String effectivePkg = (realPackageId == null) ? "" : realPackageId.trim();
        if (maxAnonymity) {
            effectivePkg = "org.telegram.messenger";
        }
        String effectiveInstaller = resolveInstaller(realInstaller, maxAnonymity, effectivePkg, isStandaloneBuild);
        String effectiveCert = maxAnonymity ? "" : (realCertFingerprint == null ? "" : realCertFingerprint.trim());
        int effectiveTz = maxAnonymity ? 0 : realTimezoneOffset;
        String effectiveToken = sanitizeDeviceToken(realDeviceToken, maxAnonymity, enablePushConnection);
        int effectivePerf = cloakEnabled ? highPerfClass : realPerfClass;

        return new ConnectionIdentity(
                effectiveModel,
                effectiveSysVer,
                cleanAppVer,
                effectiveLang,
                effectiveSysLang,
                effectiveInstaller,
                effectivePkg,
                effectiveCert,
                effectiveToken,
                effectiveTz,
                effectivePerf);
    }

    /**
     * Returns true when a proxy host is loopback, unspecified, link-local, or private RFC1918/ULA
     * so TL_inputClientProxy never leaks 127.0.0.1:&lt;ephemeral&gt; or LAN addresses to Telegram.
     */
    public static boolean isLoopbackOrPrivateProxyHost(String host) {
        if (host == null) return true;
        String h = host.trim().toLowerCase(Locale.US);
        if (h.isEmpty()) return true;
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1);
        }
        if ("localhost".equals(h) || "localhost.localdomain".equals(h)
                || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h)
                || "0.0.0.0".equals(h) || "::".equals(h)) {
            return true;
        }
        if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("169.254.")) {
            return true;
        }
        if (h.startsWith("172.")) {
            int dot2 = h.indexOf('.', 4);
            if (dot2 > 4) {
                try {
                    int secondOctet = Integer.parseInt(h.substring(4, dot2));
                    if (secondOctet >= 16 && secondOctet <= 31) {
                        return true;
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        return h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80:");
    }

    // --- Single-Egress Consistency & Hysteresis Policy ---

    public static EgressMode getActiveEgressMode() {
        return activeEgressMode;
    }

    public static String getActiveEgressLabel() {
        return activeEgressLabel;
    }

    public static long getEgressEnteredAtMs() {
        return egressEnteredAtMs;
    }

    public static void recordEgressMode(EgressMode mode, String label) {
        recordEgressMode(mode, label, System.currentTimeMillis());
    }

    public static synchronized void recordEgressMode(EgressMode mode, String label, long nowMs) {
        EgressMode nextMode = mode != null ? mode : EgressMode.LOCAL_DIRECT_OR_WSS;
        String nextLabel = label == null ? "" : label.trim();
        if (activeEgressMode != nextMode || !nextLabel.equals(activeEgressLabel)) {
            activeEgressMode = nextMode;
            activeEgressLabel = nextLabel;
            egressEnteredAtMs = nowMs;
        } else if (egressEnteredAtMs == 0L) {
            egressEnteredAtMs = nowMs;
        }
    }

    public static void resetEgressForNetworkChange() {
        resetEgressForNetworkChange(System.currentTimeMillis());
    }

    public static synchronized void resetEgressForNetworkChange(long nowMs) {
        activeEgressMode = EgressMode.LOCAL_DIRECT_OR_WSS;
        activeEgressLabel = "local";
        egressEnteredAtMs = nowMs;
    }

    /**
     * Prevents multi-DC split-egress (e.g. DC2 on ISP IP while DC1/3/4/5 spill into public relays).
     * Telegram DCs may only cascade to an L3 public relay when ALL Layer-1 DCs failed AND either the
     * user opted into auto-proxy or internal single-pinned encrypted L3 failover is allowed, or when
     * the session is already pinned to PINNED_L3_RELAY.
     */
    public static boolean shouldAllowL3RelayFallback(
            boolean isTelegramDc,
            boolean allLayer1DcsFailed,
            boolean autoProxyOptIn) {
        return shouldAllowL3RelayFallback(isTelegramDc, allLayer1DcsFailed, autoProxyOptIn, activeEgressMode);
    }

    public static boolean shouldAllowL3RelayFallback(
            boolean isTelegramDc,
            boolean allLayer1DcsFailed,
            boolean autoProxyOptIn,
            EgressMode currentMode) {
        return shouldAllowL3RelayFallback(
                isTelegramDc, allLayer1DcsFailed, autoProxyOptIn, false, currentMode);
    }

    public static boolean shouldAllowL3RelayFallback(
            boolean isTelegramDc,
            boolean allLayer1DcsFailed,
            boolean autoProxyOptIn,
            boolean internalEncryptedL3Allowed) {
        return shouldAllowL3RelayFallback(
                isTelegramDc, allLayer1DcsFailed, autoProxyOptIn, internalEncryptedL3Allowed, activeEgressMode);
    }

    public static boolean shouldAllowL3RelayFallback(
            boolean isTelegramDc,
            boolean allLayer1DcsFailed,
            boolean autoProxyOptIn,
            boolean internalEncryptedL3Allowed,
            EgressMode currentMode) {
        if (!isTelegramDc) {
            return true;
        }
        if (currentMode == EgressMode.PINNED_L3_RELAY) {
            return true;
        }
        if (!allLayer1DcsFailed) {
            return false;
        }
        return autoProxyOptIn || internalEncryptedL3Allowed;
    }

    /**
     * Breaks the 60s PINNED_L3_RELAY hysteresis deadlock when every candidate L3 relay fails,
     * allowing a single bounded direct recovery probe without per-socket split-egress churn.
     */
    public static boolean shouldProbeDirectRecoveryAfterL3Failure(
            EgressMode currentMode,
            boolean allL3RelaysFailed) {
        return currentMode == EgressMode.PINNED_L3_RELAY && allL3RelaysFailed;
    }

    /**
     * Forbids racing direct ISP against an active L3 relay on individual sockets while MTProto
     * sessions are active or inside the 60s hysteresis window.
     */
    public static boolean shouldRaceDirectAgainstL3Relay(
            EgressMode currentMode,
            long enteredAtMs,
            long nowMs,
            int activeMtprotoSessions) {
        if (currentMode != EgressMode.PINNED_L3_RELAY) {
            return true;
        }
        if (activeMtprotoSessions > 0) {
            return false;
        }
        return enteredAtMs <= 0L || (nowMs - enteredAtMs) >= EGRESS_SWITCH_HYSTERESIS_MS;
    }

    // --- Bot API Token Isolation & Redaction ---

    /** Returns true when a host identifies Telegram's Bot API endpoint (api.telegram.org). */
    public static boolean isBotApiHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.US);
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return "api.telegram.org".equals(h);
    }

    /** Returns true when a URL carries a Telegram Bot API token (/bot&lt;id&gt;:&lt;secret&gt;/...). */
    public static boolean isBotApiTokenUrl(String urlStr) {
        if (urlStr == null || urlStr.isEmpty()) return false;
        String lower = urlStr.toLowerCase(Locale.US);
        if (lower.contains("api.telegram.org/bot")) {
            return true;
        }
        return BOT_TOKEN_PATTERN.matcher(urlStr).find() && lower.contains("/bot");
    }

    /**
     * Returns true ONLY if the target URL may be sent through a third-party "?url=" HTTP relay or
     * scraped public SOCKS5/CONNECT relay. Bot API token URLs MUST NEVER traverse them.
     */
    public static boolean allowUntrustedRelayForUrl(String urlStr) {
        return !isBotApiTokenUrl(urlStr);
    }

    /** Returns true if a proxy endpoint is safe for carrying Bot API tokens (local DPI or user-explicit). */
    public static boolean isSafeBotApiProxy(boolean isLocalDpiLoopback, boolean isUserExplicit, boolean autoSelected) {
        return isLocalDpiLoopback || (isUserExplicit && !autoSelected);
    }

    /** Redacts Telegram Bot API tokens (both "bot123:ABC..." and raw "123:ABC...") from logs. */
    public static String redactBotToken(String raw) {
        if (raw == null || raw.isEmpty()) return raw == null ? "" : raw;
        return BOT_TOKEN_PATTERN.matcher(raw).replaceAll("$1$2:<REDACTED>");
    }

    // --- Read-Receipt RPC Pacing ---

    public static boolean allowReadReceiptRpc(int account) {
        return allowReadReceiptRpc(account, System.currentTimeMillis());
    }

    public static boolean allowReadReceiptRpc(int account, long nowMs) {
        Long prev = lastReadReceiptRpcAtMs.get(account);
        if (prev != null && (nowMs - prev) < READ_RECEIPT_PACING_MS && nowMs >= prev) {
            return false;
        }
        if (prev == null) {
            Long raced = lastReadReceiptRpcAtMs.putIfAbsent(account, nowMs);
            if (raced != null && (nowMs - raced) < READ_RECEIPT_PACING_MS && nowMs >= raced) {
                return false;
            }
            lastReadReceiptRpcAtMs.put(account, nowMs);
            return true;
        }
        return lastReadReceiptRpcAtMs.replace(account, prev, nowMs);
    }

    /**
     * Returns remaining milliseconds before the next viewer-lookup RPC is permitted for {@code account},
     * or 0L if allowed immediately. Callers schedule a delayed retry rather than emitting fake empty state.
     */
    public static long getReadReceiptRetryDelayMs(int account) {
        return getReadReceiptRetryDelayMs(account, System.currentTimeMillis());
    }

    public static long getReadReceiptRetryDelayMs(int account, long nowMs) {
        Long prev = lastReadReceiptRpcAtMs.get(account);
        if (prev == null || nowMs < prev) {
            return 0L;
        }
        long elapsed = nowMs - prev;
        if (elapsed >= READ_RECEIPT_PACING_MS) {
            return 0L;
        }
        return Math.max(60L, READ_RECEIPT_PACING_MS - elapsed + 25L);
    }

    public static void resetReadReceiptPacingForTest() {
        lastReadReceiptRpcAtMs.clear();
    }

    // --- Stable Process-Wide Android Mobile Chrome User-Agent ---

    /**
     * Returns ONE stable, process-wide Android Mobile Chrome User-Agent matching the device's
     * Android release version (never rotating across connections, never claiming Windows/Edge).
     */
    public static String getStableAndroidWebUa() {
        String existing = cachedStableAndroidWebUa;
        if (existing != null) {
            return existing;
        }
        int sdkInt = 34;
        try {
            Class<?> verClass = Class.forName("android.os.Build$VERSION");
            int val = verClass.getField("SDK_INT").getInt(null);
            if (val >= 21 && val <= 99) {
                sdkInt = val;
            }
        } catch (Throwable ignored) {}
        String built = buildStableAndroidWebUa(sdkInt);
        cachedStableAndroidWebUa = built;
        return built;
    }

    public static String buildStableAndroidWebUa(int sdkInt) {
        int rel = sdkToAndroidRelease(sdkInt);
        return "Mozilla/5.0 (Linux; Android " + rel + "; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36";
    }

    /** Summary line for ColgramSettingsActivity read-only sessionHygieneRow. */
    public static String getSettingsSummary(
            boolean ru,
            boolean cloakEnabled,
            boolean maxAnonymity,
            EgressMode mode) {
        String idPart;
        if (maxAnonymity) {
            idPart = ru ? "Макс. анонимность" : "Max Anonymity";
        } else if (cloakEnabled) {
            idPart = ru ? "Маскировка (SDK)" : "Normalized Cloak";
        } else {
            idPart = ru ? "Честная идентичность" : "Honest Identity";
        }
        String egressPart;
        if (mode == EgressMode.PINNED_L3_RELAY) {
            egressPart = ru ? "Единый L3-выход" : "Pinned Single L3";
        } else if (mode == EgressMode.USER_PROXY) {
            egressPart = ru ? "Единый прокси" : "Single Proxy";
        } else if (mode == EgressMode.WARP_VPN) {
            egressPart = "WARP";
        } else {
            egressPart = ru ? "Единый локальный выход" : "Single Local Egress";
        }
        return idPart + " · " + egressPart + (ru ? " · Изоляция ботов" : " · Bot Isolated");
    }
}

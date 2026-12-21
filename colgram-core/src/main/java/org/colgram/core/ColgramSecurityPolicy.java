package org.colgram.core;

import java.net.IDN;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java security/privacy audit policy, URL tracker sanitizer, WebView User-Agent cloaker,
 * and log secret redactor for Colgram's built-in Defender Bot ("Бот-защитник Colgram").
 *
 * Kept free of Android framework dependencies so every rule runs under host JVM unit tests
 * as well as on device.
 */
public final class ColgramSecurityPolicy {

    public static final int STATUS_SEALED = 0;
    public static final int STATUS_AUTO_FIXED = 1;
    public static final int STATUS_WARNING = 2;
    public static final int STATUS_NEEDS_USER_ACTION = 3;

    private static final Set<String> TRACKING_PARAMS = new HashSet<>(Arrays.asList(
            "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
            "utm_id", "utm_source_platform", "utm_creative_format", "utm_marketing_tactic",
            "fbclid", "gclid", "dclid", "gbraid", "wbraid", "yclid", "ysclid", "_openstat",
            "mc_cid", "mc_eid", "igshid", "igsh", "si", "ref_src", "ref_url", "spm",
            "wickedid", "twclid", "ttclid", "oly_anon_id", "oly_enc_id", "__s", "vero_id"
    ));

    private static final Pattern BOT_TOKEN_PATTERN = Pattern.compile("(?<![0-9])(\\d{6,14}):([A-Za-z0-9_-]{20,64})(?![A-Za-z0-9_-])");
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)(Authorization\\s*[:=]\\s*Bearer\\s+)([A-Za-z0-9._~+/-]+=*)");
    private static final Pattern PHONE_PATTERN = Pattern.compile("(?<![A-Za-z0-9_])(\\+\\d{7,15})(?![A-Za-z0-9_])");
    private static final Pattern MTPROXY_KV_SECRET_PATTERN = Pattern.compile("(?i)(\\bsecret\\s*[:=]\\s*)([0-9a-f]{32,128}|[A-Za-z0-9_-]{24,128})");
    private static final Pattern MTPROXY_HEX_SECRET_PATTERN = Pattern.compile("(?i)(?<![0-9a-f])(?:ee|dd)[0-9a-f]{30,126}(?![0-9a-f])");
    private static final Pattern KV_SECRET_PATTERN = Pattern.compile("(?i)(\\b(?:pass(?:word)?|pwd|proxy_?pass|api_?hash)\\s*[:=]\\s*)([^\\s&;,'\"\\r\\n]+)");
    private static final Pattern URI_USERINFO_PASS_PATTERN = Pattern.compile("(?i)([a-z][a-z0-9+.-]{0,15}://[^/\\s:@]+:)([^@\\s/]+)(@)");
    private static final Pattern COOKIE_HEADER_PATTERN = Pattern.compile("(?i)((?:Set-)?Cookie\\s*:\\s*)([^\\r\\n]+)");
    private static final Pattern API_KEY_PATTERN = Pattern.compile("(?<![A-Za-z0-9_-])(?:sk-[A-Za-z0-9_-]{16,}|gh[po]_[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,})(?![A-Za-z0-9_-])");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,253}\\.[A-Za-z]{2,24}(?![A-Za-z0-9._%+-])");
    private static final Pattern IPV4_PATTERN = Pattern.compile("(?<![0-9.])(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(?![0-9.])");
    private static final Pattern CRASH_HEADER_PATTERN = Pattern.compile("=====\\s*(\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2})\\s+([a-zA-Z0-9_-]+)\\s*=====");

    public static final class SanitizedUrlResult {
        public final String url;
        public final int strippedCount;

        public SanitizedUrlResult(String url, int strippedCount) {
            this.url = url;
            this.strippedCount = strippedCount;
        }
    }

    public static final class UrlThreatReport {
        public final boolean isCleartextHttp;
        public final boolean isPunycodeHomograph;
        public final boolean hasUserinfoTrick;
        public final int strippedTrackers;
        public final String sanitizedUrl;

        public UrlThreatReport(boolean isCleartextHttp, boolean isPunycodeHomograph,
                               boolean hasUserinfoTrick, int strippedTrackers, String sanitizedUrl) {
            this.isCleartextHttp = isCleartextHttp;
            this.isPunycodeHomograph = isPunycodeHomograph;
            this.hasUserinfoTrick = hasUserinfoTrick;
            this.strippedTrackers = strippedTrackers;
            this.sanitizedUrl = sanitizedUrl;
        }

        public boolean hasHighRiskWarning() {
            return isPunycodeHomograph || hasUserinfoTrick;
        }
    }

    public static final class AuditFinding {
        public final String id;
        public final String category;
        public final String title;
        public final String detail;
        public final int status;

        public AuditFinding(String id, String category, String title, String detail, int status) {
            this.id = id;
            this.category = category;
            this.title = title;
            this.detail = detail;
            this.status = status;
        }

        public String statusBadge() {
            if (status == STATUS_SEALED) return "OK";
            if (status == STATUS_AUTO_FIXED) return "ИСПРАВЛЕНО";
            if (status == STATUS_NEEDS_USER_ACTION) return "НУЖНО ДЕЙСТВИЕ";
            return "ОТКРЫТА ДЫРА";
        }
    }

    public static final class CrashSummary {
        public final int totalRecent;
        public final int oomCount;
        public final int nativeSignalCount;
        public final int javaExceptionCount;
        public final String latestKind;
        public final String latestTimestamp;
        public final String latestSummary;

        public CrashSummary(int totalRecent, int oomCount, int nativeSignalCount, int javaExceptionCount,
                            String latestKind, String latestTimestamp, String latestSummary) {
            this.totalRecent = totalRecent;
            this.oomCount = oomCount;
            this.nativeSignalCount = nativeSignalCount;
            this.javaExceptionCount = javaExceptionCount;
            this.latestKind = latestKind == null ? "" : latestKind;
            this.latestTimestamp = latestTimestamp == null ? "" : latestTimestamp;
            this.latestSummary = latestSummary == null ? "" : latestSummary;
        }
    }

    private ColgramSecurityPolicy() {}

    /**
     * Strips tracking query parameters (UTM, fbclid, gclid, yclid, si, igshid, etc.)
     * while preserving functional parameters (like `?start=...`, `?v=...`, `?q=...`) and fragment.
     */
    public static SanitizedUrlResult sanitizeTrackingUrl(String rawUrl) {
        if (rawUrl == null) return new SanitizedUrlResult("", 0);
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty()) return new SanitizedUrlResult(trimmed, 0);

        String lowerScheme = trimmed.toLowerCase(Locale.ROOT);
        if (!lowerScheme.startsWith("http://") && !lowerScheme.startsWith("https://")) {
            return new SanitizedUrlResult(trimmed, 0);
        }

        int hashIdx = trimmed.indexOf('#');
        String fragment = hashIdx >= 0 ? trimmed.substring(hashIdx) : "";
        String beforeHash = hashIdx >= 0 ? trimmed.substring(0, hashIdx) : trimmed;

        int qIdx = beforeHash.indexOf('?');
        if (qIdx < 0 || qIdx == beforeHash.length() - 1) {
            return new SanitizedUrlResult(trimmed, 0);
        }

        String base = beforeHash.substring(0, qIdx);
        String query = beforeHash.substring(qIdx + 1);
        String[] pairs = query.split("&");
        List<String> kept = new ArrayList<>(pairs.length);
        int stripped = 0;

        for (String pair : pairs) {
            if (pair == null || pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
            String keyLower = rawKey.toLowerCase(Locale.ROOT).trim();
            if (isTrackingParameter(keyLower)) {
                stripped++;
            } else {
                kept.add(pair);
            }
        }

        if (stripped == 0) {
            return new SanitizedUrlResult(trimmed, 0);
        }
        StringBuilder out = new StringBuilder(base);
        if (!kept.isEmpty()) {
            out.append('?');
            for (int i = 0; i < kept.size(); i++) {
                if (i > 0) out.append('&');
                out.append(kept.get(i));
            }
        }
        out.append(fragment);
        return new SanitizedUrlResult(out.toString(), stripped);
    }

    private static boolean isTrackingParameter(String keyLower) {
        if (keyLower.isEmpty()) return false;
        if (TRACKING_PARAMS.contains(keyLower)) return true;
        return keyLower.startsWith("utm_");
    }

    /** Inspects a link for homograph punycode domains, userinfo deception, plaintext HTTP, and trackers. */
    public static UrlThreatReport inspectUrl(String rawUrl, boolean stripTrackers) {
        SanitizedUrlResult res = stripTrackers
                ? sanitizeTrackingUrl(rawUrl)
                : new SanitizedUrlResult(rawUrl == null ? "" : rawUrl.trim(), 0);
        String clean = res.url;
        boolean cleartext = false;
        boolean punycode = false;
        boolean userinfo = false;
        try {
            String scheme = "";
            String rawAuthority = null;
            String rawUserInfo = null;
            String actualHost = null;
            try {
                URI uri = URI.create(clean);
                scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                rawAuthority = uri.getRawAuthority();
                rawUserInfo = uri.getRawUserInfo();
                actualHost = uri.getHost();
            } catch (IllegalArgumentException unencodedErr) {
                // Fallback parser for URLs containing unencoded spaces, Cyrillic paths, pipes, etc.
                int sep = clean.indexOf("://");
                if (sep > 0) {
                    scheme = clean.substring(0, sep).trim().toLowerCase(Locale.ROOT);
                    String rest = clean.substring(sep + 3);
                    int end = rest.length();
                    for (int i = 0; i < rest.length(); i++) {
                        char ch = rest.charAt(i);
                        if (ch == '/' || ch == '?' || ch == '#' || ch == '\\') {
                            end = i;
                            break;
                        }
                    }
                    rawAuthority = rest.substring(0, end);
                    int at = rawAuthority.lastIndexOf('@');
                    if (at >= 0) {
                        rawUserInfo = rawAuthority.substring(0, at);
                    }
                }
            }
            if (rawUserInfo != null && !rawUserInfo.isEmpty()) {
                userinfo = true;
            }
            String domain = null;
            if (rawAuthority != null && !rawAuthority.isEmpty()) {
                int at = rawAuthority.lastIndexOf('@');
                if (at > 0) {
                    userinfo = true;
                }
                domain = at >= 0 ? rawAuthority.substring(at + 1) : rawAuthority;
                int colon = domain.lastIndexOf(':');
                if (colon > 0 && !domain.startsWith("[")) {
                    domain = domain.substring(0, colon);
                }
            }
            String hostForLoopback = (actualHost != null && !actualHost.isEmpty()) ? actualHost : domain;
            if ("http".equals(scheme) && hostForLoopback != null && !hostForLoopback.isEmpty()) {
                if (!ColgramDohResolver.isLoopbackHost(hostForLoopback)) {
                    cleartext = true;
                }
            }
            if (domain != null && !domain.isEmpty()) {
                String lowerDomain = domain.toLowerCase(Locale.ROOT);
                if (lowerDomain.contains("xn--")) {
                    punycode = true;
                } else {
                    try {
                        String ascii = IDN.toASCII(domain).toLowerCase(Locale.ROOT);
                        if (ascii.contains("xn--")) {
                            punycode = true;
                        }
                    } catch (Throwable idnErr) {
                        for (int i = 0; i < domain.length(); i++) {
                            if (domain.charAt(i) > 0x7F) {
                                punycode = true;
                                break;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return new UrlThreatReport(cleartext, punycode, userinfo, res.strippedCount, clean);
    }

    /**
     * Builds a hardware-cloaked WebView User-Agent string so Mini Apps and in-app web pages
     * cannot fingerprint the real Build.MANUFACTURER / Build.MODEL / OS build.
     */
    public static String buildCloakedWebViewUserAgent(
            String originalUa,
            String spoofModel,
            String spoofSystemVersion,
            boolean cloakEnabled,
            boolean appendTelegramBotTag,
            String appVersionName,
            String perfClass) {
        String base = originalUa == null ? "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36" : originalUa;
        // Make idempotent when re-invoked cleanly by multiple WebView setup hooks.
        base = base.replaceAll("\\s+Telegram-(?:Android|iOS)/[^)]*\\)", "");
        base = base.replace("; wv)", ")");
        base = base.replaceAll("Version/[\\d.]+\\s*", "");

        String modelToken = (spoofModel == null || spoofModel.trim().isEmpty()) ? "Google Pixel 8 Pro" : spoofModel.trim();
        // Keep Android WebView UA strictly coherent with Android WebKit/Chromium engine (never mix iPhone OS + Telegram-Android).
        if (modelToken.toLowerCase(Locale.US).contains("iphone")
                || modelToken.toLowerCase(Locale.US).contains("ipad")) {
            modelToken = "Google Pixel 8 Pro";
        }
        String androidVer = extractAndroidRelease(spoofSystemVersion);
        String sdkNum = extractSdkInt(spoofSystemVersion);

        if (cloakEnabled) {
            base = base.replaceAll("\\(Linux;\\s*Android[^)]*\\)", "(Linux; Android " + androidVer + "; K)");
        }

        if (appendTelegramBotTag) {
            String ver = (appVersionName == null || appVersionName.trim().isEmpty()) ? "12.10.6" : appVersionName.trim();
            ver = ColgramSessionHygiene.stripColgramVersionPreservingBuild(ver);
            String perf = (perfClass == null || perfClass.trim().isEmpty()) ? "HIGH" : perfClass.trim();
            base = base + " Telegram-Android/" + ver + " (" + modelToken + "; Android " + androidVer + "; SDK " + sdkNum + "; " + perf + ")";
        }
        return base;
    }

    /**
     * Generates a safe JS shim executed at document start to cloak Chromium Client Hints
     * (`navigator.userAgentData.getHighEntropyValues`), `navigator.platform`, CPU/RAM hints, and
     * WebGL GPU renderer strings inside Mini Apps and in-app WebViews.
     */
    public static String buildWebViewSpoofJs(String spoofModel, String spoofSystemVersion, boolean cloakEnabled) {
        boolean maxAnon = ColgramConfig.isMaxAnonymityEnabled();
        return buildWebViewSpoofJs(spoofModel, spoofSystemVersion, cloakEnabled, maxAnon, cloakEnabled || maxAnon);
    }

    /** Overload allowing callers to control UTC timezone spoofing independently of device cloak. */
    public static String buildWebViewSpoofJs(
            String spoofModel,
            String spoofSystemVersion,
            boolean cloakEnabled,
            boolean maskTimezoneUtc) {
        return buildWebViewSpoofJs(spoofModel, spoofSystemVersion, cloakEnabled, maskTimezoneUtc,
                cloakEnabled || maskTimezoneUtc);
    }

    /**
     * Full overload decoupling WebRTC STUN/ICE blocking from device cloak so WebView hardening
     * and Max Anonymity always block {@code RTCPeerConnection} even when device cloak is OFF.
     */
    public static String buildWebViewSpoofJs(
            String spoofModel,
            String spoofSystemVersion,
            boolean cloakEnabled,
            boolean maskTimezoneUtc,
            boolean blockWebRtc) {
        boolean shouldBlockRtc = blockWebRtc || cloakEnabled;
        if (!cloakEnabled && !maskTimezoneUtc && !shouldBlockRtc) {
            return "";
        }
        StringBuilder body = new StringBuilder(1024);
        body.append("(function(){try{if(window.__colgramCloakApplied)return;window.__colgramCloakApplied=true;");
        if (cloakEnabled) {
            String model = (spoofModel == null || spoofModel.trim().isEmpty()) ? "Google Pixel 8 Pro" : spoofModel.trim();
            if (model.toLowerCase(Locale.US).contains("iphone")
                    || model.toLowerCase(Locale.US).contains("ipad")) {
                model = "Google Pixel 8 Pro";
            }
            String escModel = jsEscape(model);
            String osVer = jsEscape(extractAndroidRelease(spoofSystemVersion));
            String platform = "Android";
            String navPlatform = "Linux armv8l";
            body.append("var m='").append(escModel).append("',pv='").append(osVer).append("',pl='").append(platform).append("';")
                .append("try{Object.defineProperty(navigator,'platform',{get:function(){return '").append(navPlatform).append("';},configurable:true});}catch(e){}")
                .append("try{Object.defineProperty(navigator,'hardwareConcurrency',{get:function(){return 8;},configurable:true});}catch(e){}")
                .append("try{Object.defineProperty(navigator,'deviceMemory',{get:function(){return 8;},configurable:true});}catch(e){}")
                .append("try{var uad={brands:[{brand:'Chromium',version:'130'},{brand:'Not_A Brand',version:'24'}],mobile:true,platform:pl,")
                .append("getHighEntropyValues:function(h){return Promise.resolve({architecture:'arm',bitness:'64',brands:this.brands,mobile:true,model:m,platform:pl,platformVersion:pv,uaFullVersion:'130.0.0.0'});},")
                .append("toJSON:function(){return{brands:this.brands,mobile:true,platform:pl};}};")
                .append("Object.defineProperty(navigator,'userAgentData',{get:function(){return uad;},configurable:true});}catch(e){}")
                .append("var maskGl=function(p){if(!p||!p.prototype||!p.prototype.getParameter)return;")
                .append("var orig=p.prototype.getParameter;p.prototype.getParameter=function(k){")
                .append("if(k===37445)return 'Google Inc. (ARM)';")
                .append("if(k===37446)return 'ANGLE (ARM, Immortalis-G715, OpenGL ES 3.2)';")
                .append("return orig.apply(this,arguments);};};")
                .append("maskGl(window.WebGLRenderingContext);maskGl(window.WebGL2RenderingContext);");
        }
        if (maskTimezoneUtc) {
            body.append("try{Date.prototype.getTimezoneOffset=function(){return 0;};")
                .append("if(window.Intl&&Intl.DateTimeFormat&&Intl.DateTimeFormat.prototype&&Intl.DateTimeFormat.prototype.resolvedOptions){")
                .append("var _origResolved=Intl.DateTimeFormat.prototype.resolvedOptions;")
                .append("Intl.DateTimeFormat.prototype.resolvedOptions=function(){")
                .append("var r=_origResolved.apply(this,arguments);if(r&&typeof r==='object')r.timeZone='UTC';return r;};}}catch(e){}");
        }
        if (shouldBlockRtc) {
            body.append("try{var blockRtc=function(name){if(!(name in window))return;")
                .append("var BlockedRtc=function(){throw new DOMException('WebRTC disabled by Colgram privacy policy','SecurityError');};")
                .append("Object.defineProperty(window,name,{value:BlockedRtc,configurable:true,writable:false});};")
                .append("blockRtc('RTCPeerConnection');blockRtc('webkitRTCPeerConnection');}catch(e){}");
        }
        body.append("}catch(e){}})();");
        return body.toString();
    }

    private static String jsEscape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "").replace("\r", "");
    }

    private static String extractAndroidRelease(String spoofSys) {
        if (spoofSys == null) return "14";
        Matcher m = Pattern.compile("Android\\s*(\\d+(?:\\.\\d+)?)", Pattern.CASE_INSENSITIVE).matcher(spoofSys);
        if (m.find()) return m.group(1);
        Matcher sdk = Pattern.compile("SDK\\s*(\\d+)", Pattern.CASE_INSENSITIVE).matcher(spoofSys);
        if (sdk.find()) {
            try {
                return String.valueOf(ColgramSessionHygiene.sdkToAndroidRelease(Integer.parseInt(sdk.group(1))));
            } catch (NumberFormatException ignored) {}
        }
        return "14";
    }

    private static String extractSdkInt(String spoofSys) {
        if (spoofSys == null) return "34";
        Matcher m = Pattern.compile("SDK\\s*(\\d+)", Pattern.CASE_INSENSITIVE).matcher(spoofSys);
        return m.find() ? m.group(1) : "34";
    }

    /**
     * Redacts Telegram bot tokens, Bearer headers, phone numbers, MTProxy hex secrets,
     * proxy/URI passwords, api_hash, Cookie headers, API keys, emails, and non-loopback IPv4s.
     */
    public static String redactSensitiveLogs(String raw) {
        if (raw == null || raw.isEmpty()) return raw == null ? "" : raw;
        String out = BOT_TOKEN_PATTERN.matcher(raw).replaceAll("$1:<REDACTED_TOKEN>");
        out = BEARER_PATTERN.matcher(out).replaceAll("$1<REDACTED_BEARER>");
        out = COOKIE_HEADER_PATTERN.matcher(out).replaceAll("$1<REDACTED_COOKIE>");
        out = MTPROXY_KV_SECRET_PATTERN.matcher(out).replaceAll("$1<REDACTED_SECRET>");
        out = KV_SECRET_PATTERN.matcher(out).replaceAll("$1<REDACTED_SECRET>");
        if (out.indexOf("://") >= 0 && out.indexOf('@') >= 0) {
            out = URI_USERINFO_PASS_PATTERN.matcher(out).replaceAll("$1<REDACTED_PASS>$3");
        }
        out = API_KEY_PATTERN.matcher(out).replaceAll("<REDACTED_API_KEY>");
        out = MTPROXY_HEX_SECRET_PATTERN.matcher(out).replaceAll("<REDACTED_MTPROXY_SECRET>");
        if (out.indexOf('@') >= 0) {
            out = EMAIL_PATTERN.matcher(out).replaceAll("<REDACTED_EMAIL>");
        }
        out = PHONE_PATTERN.matcher(out).replaceAll("+<REDACTED_PHONE>");
        out = redactNonLoopbackIpv4(out);
        return out;
    }

    private static String redactNonLoopbackIpv4(String input) {
        if (input.indexOf('.') < 0) return input;
        Matcher m = IPV4_PATTERN.matcher(input);
        StringBuffer sb = null;
        while (m.find()) {
            int a, b, c, d;
            try {
                a = Integer.parseInt(m.group(1));
                b = Integer.parseInt(m.group(2));
                c = Integer.parseInt(m.group(3));
                d = Integer.parseInt(m.group(4));
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (a > 255 || b > 255 || c > 255 || d > 255) continue;
            if (a == 127 || (a == 0 && b == 0 && c == 0 && d == 0)) continue;
            if (sb == null) sb = new StringBuffer(input.length());
            m.appendReplacement(sb, "<REDACTED_IP>");
        }
        if (sb == null) return input;
        m.appendTail(sb);
        return sb.toString();
    }

    /** Pure-Java classifier for ColgramCrashGuard log entries within {@code windowMs}. */
    public static CrashSummary analyzeCrashLog(String logText, long nowMs, long windowMs) {
        if (logText == null || logText.trim().isEmpty()) {
            return new CrashSummary(0, 0, 0, 0, "", "", "");
        }
        Matcher m = CRASH_HEADER_PATTERN.matcher(logText);
        List<Integer> starts = new ArrayList<>();
        List<Integer> bodyStarts = new ArrayList<>();
        List<String> timestamps = new ArrayList<>();
        List<String> kinds = new ArrayList<>();
        while (m.find()) {
            starts.add(m.start());
            bodyStarts.add(m.end());
            timestamps.add(m.group(1));
            kinds.add(m.group(2));
        }
        if (starts.isEmpty()) {
            return new CrashSummary(0, 0, 0, 0, "", "", "");
        }
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        int total = 0;
        int oom = 0;
        int nat = 0;
        int javaEx = 0;
        String lastKind = "";
        String lastTs = "";
        String lastSum = "";
        for (int i = 0; i < starts.size(); i++) {
            String kind = kinds.get(i).toLowerCase(Locale.ROOT);
            if ("note".equals(kind)) continue;
            String tsStr = timestamps.get(i);
            if (windowMs > 0L && nowMs > 0L) {
                try {
                    java.util.Date parsed = sdf.parse(tsStr);
                    if (parsed != null) {
                        long age = nowMs - parsed.getTime();
                        if (age > windowMs) continue;
                    }
                } catch (Throwable ignored) {}
            }
            int bStart = bodyStarts.get(i);
            int bEnd = (i + 1 < starts.size()) ? starts.get(i + 1) : logText.length();
            String body = logText.substring(bStart, bEnd).trim();
            total++;
            boolean isNative = kind.contains("native") || kind.contains("signal")
                    || body.contains("SIGSEGV") || body.contains("SIGABRT") || body.contains("SIGBUS");
            boolean isOom = body.contains("OutOfMemoryError") || body.contains("OOM");
            if (isOom) oom++;
            if (isNative) nat++;
            else javaEx++;
            lastKind = isOom ? "oom" : (isNative ? "native" : kind);
            lastTs = tsStr;
            String firstLine = "";
            for (String ln : body.split("\\r?\\n")) {
                String t = ln.trim();
                if (!t.isEmpty() && !t.startsWith("thread:")) {
                    firstLine = t.length() > 140 ? t.substring(0, 140) : t;
                    break;
                }
            }
            lastSum = firstLine;
        }
        return new CrashSummary(total, oom, nat, javaEx, lastKind, lastTs, lastSum);
    }

    /** True when a loopback Telegram proxy points to a dead/mismatched port while local DPI is active. */
    public static boolean isLoopbackPortStale(String proxyHost, int proxyPort, int activeDpiPort) {
        if (proxyHost == null || activeDpiPort <= 0 || proxyPort <= 0) return false;
        String h = proxyHost.trim().toLowerCase(Locale.ROOT);
        boolean isLoopback = "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h);
        return isLoopback && proxyPort != activeDpiPort;
    }

    /** Formats a redacted, user-shareable Defender diagnostic report with zero raw secrets/PII. */
    public static String formatRedactedDiagnosticReport(
            String trigger, int scorePercent, List<AuditFinding> findings, String extraContext) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Colgram Defender Diagnostic Report ===\n");
        sb.append("Trigger: ").append(trigger == null ? "manual" : trigger).append('\n');
        sb.append("Score: ").append(scorePercent).append("%\n");
        if (findings != null) {
            int ok = 0, fixed = 0, warn = 0, action = 0;
            for (AuditFinding f : findings) {
                if (f == null) continue;
                if (f.status == STATUS_SEALED) ok++;
                else if (f.status == STATUS_AUTO_FIXED) fixed++;
                else if (f.status == STATUS_NEEDS_USER_ACTION) action++;
                else warn++;
            }
            sb.append("Summary: OK=").append(ok)
                    .append(" FIXED=").append(fixed)
                    .append(" WARN=").append(warn)
                    .append(" NEEDS_ACTION=").append(action).append("\n\n");
            for (AuditFinding f : findings) {
                if (f == null) continue;
                sb.append('[').append(f.statusBadge()).append("] ")
                        .append(f.id).append(" (").append(f.category).append("): ")
                        .append(f.title).append(" — ").append(f.detail).append('\n');
            }
        }
        if (extraContext != null && !extraContext.trim().isEmpty()) {
            sb.append("\n--- Diagnostics ---\n").append(extraContext.trim()).append('\n');
        }
        return redactSensitiveLogs(sb.toString());
    }

    /** Computes an integer security posture percentage (0..100) from audit findings. */
    public static int computeScorePercent(List<AuditFinding> findings) {
        if (findings == null || findings.isEmpty()) return 100;
        int closed = 0;
        for (AuditFinding f : findings) {
            if (f != null && (f.status == STATUS_SEALED || f.status == STATUS_AUTO_FIXED)) {
                closed++;
            }
        }
        return Math.round((closed * 100.0f) / findings.size());
    }
}

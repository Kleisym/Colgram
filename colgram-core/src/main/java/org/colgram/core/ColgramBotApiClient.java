package org.colgram.core;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertPathValidatorException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * RU DPI-proof 5-rung end-to-end TLS HTTPS client for Official Telegram Bot API 9.4+.
 *
 * Security invariants:
 * - NEVER routes bot tokens through ColgramHttp.viaConfiguredRelay, URL-forwarding relays,
 *   or scraped public proxies.
 * - End-to-end TLS directly to https://api.telegram.org/bot<TOKEN>/<method> with real
 *   hostname/SNI verification and redirects disabled.
 * - Token redaction (bot<REDACTED>) applied on every exception, failure log, and diagnostic.
 * - Chunked 64 KiB streaming multipart upload for photos/videos/documents/animations/audio.
 */
public final class ColgramBotApiClient {

    private static final String TAG = "ColgramBotApiClient";
    private static final String BOT_API_HOST = "api.telegram.org";
    private static final int BOT_API_PORT = 443;
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int JSON_READ_TIMEOUT_MS = 18000;
    private static final int UPLOAD_READ_TIMEOUT_MS = 60000;
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int UPLOAD_CHUNK_BYTES = 65536;

    private ColgramBotApiClient() {}

    @FunctionalInterface
    private interface BodyWriter {
        void write(OutputStream out) throws IOException;
    }

    @FunctionalInterface
    interface GridAndEntitiesSender {
        ColgramBotApiPayload.ApiResponse send(
                ColgramPostButtonsModel.Grid grid,
                List<ColgramBotApiPayload.EntitySpec> entities) throws IOException;
    }

    /**
     * Progressively strips only the rejected custom-emoji target (button icons vs text/caption
     * custom_emoji entities, or both if still rejected), preserving all other formatting spans,
     * colored buttons, and standard fallback Unicode emojis.
     *
     * strippedFlagsOut[0] = button icon custom emojis stripped
     * strippedFlagsOut[1] = text/caption custom_emoji entities stripped
     */
    static ColgramBotApiPayload.ApiResponse executeWithProgressiveCustomEmojiFallback(
            ColgramPostButtonsModel.Grid grid,
            List<ColgramBotApiPayload.EntitySpec> entities,
            boolean[] strippedFlagsOut,
            GridAndEntitiesSender sender) throws IOException {
        if (strippedFlagsOut != null) {
            if (strippedFlagsOut.length > 0) strippedFlagsOut[0] = false;
            if (strippedFlagsOut.length > 1) strippedFlagsOut[1] = false;
        }
        ColgramBotApiPayload.ApiResponse resp = sender.send(grid, entities);
        boolean hasIcons = grid != null && grid.hasIconCustomEmojiIds();
        boolean hasTextCustomEmoji = ColgramBotApiPayload.hasCustomEmojiEntities(entities);
        if (resp == null || resp.ok || (!hasIcons && !hasTextCustomEmoji)
                || !ColgramBotApiPayload.isCustomEmojiRejectedError(resp)) {
            return resp;
        }

        boolean preferStripIconsFirst = !hasTextCustomEmoji
                || (hasIcons && ColgramBotApiPayload.isButtonIconSpecificEmojiError(resp));

        ColgramPostButtonsModel.Grid curGrid = grid;
        List<ColgramBotApiPayload.EntitySpec> curEntities = entities;
        boolean iconsStripped = false;
        boolean textEmojisStripped = false;

        if (preferStripIconsFirst) {
            curGrid = grid.withoutIconCustomEmojiIds();
            iconsStripped = true;
        } else {
            curEntities = ColgramBotApiPayload.withoutCustomEmojiEntities(entities);
            textEmojisStripped = true;
        }

        ColgramBotApiPayload.ApiResponse retryResp = sender.send(curGrid, curEntities);
        if (retryResp != null && !retryResp.ok && ColgramBotApiPayload.isCustomEmojiRejectedError(retryResp)) {
            if (!iconsStripped && hasIcons) {
                curGrid = grid.withoutIconCustomEmojiIds();
                iconsStripped = true;
                retryResp = sender.send(curGrid, curEntities);
            } else if (!textEmojisStripped && hasTextCustomEmoji) {
                curEntities = ColgramBotApiPayload.withoutCustomEmojiEntities(entities);
                textEmojisStripped = true;
                retryResp = sender.send(curGrid, curEntities);
            }
        }

        if (retryResp != null && retryResp.ok && strippedFlagsOut != null) {
            if (strippedFlagsOut.length > 0 && iconsStripped) {
                strippedFlagsOut[0] = true;
            }
            if (strippedFlagsOut.length > 1 && textEmojisStripped) {
                strippedFlagsOut[1] = true;
            }
        }
        return retryResp;
    }

    public static ColgramBotApiPayload.ApiResponse getMe(String token, boolean ru) throws IOException {
        return executeGet(token, "getMe", ru);
    }

    public static ColgramBotApiPayload.ApiResponse getChatMember(
            String token, long chatId, long userId, boolean ru) throws IOException {
        String json = ColgramBotApiPayload.buildGetChatMemberJson(chatId, userId);
        return executeJsonPost(token, "getChatMember", json, ru);
    }

    public static ColgramBotApiPayload.ApiResponse sendMessageJson(
            String token, String jsonBody, boolean ru) throws IOException {
        return executeJsonPost(token, "sendMessage", jsonBody, ru);
    }

    public static ColgramBotApiPayload.ApiResponse sendMessageWithGridFallback(
            String token,
            long chatId,
            String text,
            List<ColgramBotApiPayload.EntitySpec> entities,
            ColgramPostButtonsModel.Grid grid,
            ColgramPostButtonsModel.PostOptions options,
            long messageThreadId,
            int replyToMessageId,
            boolean ru,
            boolean[] strippedIconsOut) throws IOException {
        return executeWithProgressiveCustomEmojiFallback(
                grid, entities, strippedIconsOut,
                (curGrid, curEntities) -> sendMessageJson(
                        token,
                        ColgramBotApiPayload.buildSendMessageJson(
                                chatId, text, curEntities, curGrid, options, messageThreadId, replyToMessageId),
                        ru));
    }

    public static ColgramBotApiPayload.ApiResponse editMessageReplyMarkup(
            String token, String jsonBody, boolean ru) throws IOException {
        return executeJsonPost(token, "editMessageReplyMarkup", jsonBody, ru);
    }

    public static ColgramBotApiPayload.ApiResponse editReplyMarkupWithGridFallback(
            String token,
            long chatId,
            int messageId,
            ColgramPostButtonsModel.Grid grid,
            boolean ru,
            boolean[] strippedIconsOut) throws IOException {
        if (strippedIconsOut != null) {
            if (strippedIconsOut.length > 0) strippedIconsOut[0] = false;
            if (strippedIconsOut.length > 1) strippedIconsOut[1] = false;
        }
        String json = ColgramBotApiPayload.buildEditReplyMarkupJson(chatId, messageId, grid);
        ColgramBotApiPayload.ApiResponse resp = editMessageReplyMarkup(token, json, ru);
        if (!resp.ok && grid != null && grid.hasIconCustomEmojiIds()
                && ColgramBotApiPayload.isCustomEmojiRejectedError(resp)) {
            ColgramPostButtonsModel.Grid fallbackGrid = grid.withoutIconCustomEmojiIds();
            String retryJson = ColgramBotApiPayload.buildEditReplyMarkupJson(chatId, messageId, fallbackGrid);
            ColgramBotApiPayload.ApiResponse retryResp = editMessageReplyMarkup(token, retryJson, ru);
            if ((retryResp.ok || retryResp.notModified) && strippedIconsOut != null && strippedIconsOut.length > 0) {
                strippedIconsOut[0] = true;
            }
            return retryResp;
        }
        return resp;
    }

    public static ColgramBotApiPayload.ApiResponse sendMediaWithGridFallback(
            String token,
            long chatId,
            ColgramBotApiPayload.MediaKind kind,
            String caption,
            List<ColgramBotApiPayload.EntitySpec> captionEntities,
            ColgramPostButtonsModel.Grid grid,
            ColgramPostButtonsModel.PostOptions options,
            long messageThreadId,
            int replyToMessageId,
            File mediaFile,
            String displayFileName,
            String mimeType,
            boolean ru,
            boolean[] strippedIconsOut) throws IOException {
        return executeWithProgressiveCustomEmojiFallback(
                grid, captionEntities, strippedIconsOut,
                (curGrid, curEntities) -> sendMediaMultipart(
                        token,
                        kind,
                        ColgramBotApiPayload.buildMediaMultipartFields(
                                chatId, kind, caption, curEntities, curGrid, options, messageThreadId, replyToMessageId),
                        mediaFile,
                        displayFileName,
                        mimeType,
                        ru));
    }

    public static ColgramBotApiPayload.ApiResponse sendMediaMultipart(
            String token,
            ColgramBotApiPayload.MediaKind kind,
            Map<String, String> fields,
            File mediaFile,
            String displayFileName,
            String mimeType,
            boolean ru) throws IOException {
        if (kind == null || kind == ColgramBotApiPayload.MediaKind.NONE) {
            throw new IOException(ru ? "Не выбран тип медиа" : "Missing media kind");
        }
        if (mediaFile == null || !mediaFile.isFile() || mediaFile.length() <= 0L) {
            throw new IOException(ru ? "Файл медиа не найден или пуст" : "Media file is missing or empty");
        }
        if (mediaFile.length() > kind.maxSizeBytes) {
            long maxMb = kind.maxSizeBytes / (1024L * 1024L);
            throw new IOException(ru
                    ? "Файл превышает лимит Bot API (" + maxMb + " МБ)"
                    : "File exceeds Bot API upload limit (" + maxMb + " MB)");
        }
        final String safeName = ColgramBotApiPayload.sanitizeDispositionToken(
                displayFileName != null && !displayFileName.trim().isEmpty()
                        ? displayFileName
                        : mediaFile.getName(),
                "media.bin");
        final String safeMime = (mimeType != null && !mimeType.trim().isEmpty())
                ? mimeType.trim()
                : "application/octet-stream";

        final String urlStr = ColgramBotApiPayload.buildMethodUrl(token, kind.methodName);
        final String boundary = ColgramBotApiPayload.newMultipartBoundary();
        return executeWith5Rungs(
                urlStr,
                "POST",
                "multipart/form-data; boundary=" + boundary,
                UPLOAD_READ_TIMEOUT_MS,
                true,
                out -> {
                    try (FileInputStream fis = new FileInputStream(mediaFile)) {
                        ColgramBotApiPayload.writeMultipartBody(
                                out, boundary, fields, kind.fieldName, safeName, safeMime, fis);
                    }
                },
                ru);
    }

    private static ColgramBotApiPayload.ApiResponse executeGet(
            String token, String method, boolean ru) throws IOException {
        String urlStr = ColgramBotApiPayload.buildMethodUrl(token, method);
        return executeWith5Rungs(urlStr, "GET", null, JSON_READ_TIMEOUT_MS, false, null, ru);
    }

    private static ColgramBotApiPayload.ApiResponse executeJsonPost(
            String token, String method, String jsonBody, boolean ru) throws IOException {
        String urlStr = ColgramBotApiPayload.buildMethodUrl(token, method);
        byte[] payload = (jsonBody == null ? "{}" : jsonBody).getBytes(StandardCharsets.UTF_8);
        return executeWith5Rungs(
                urlStr,
                "POST",
                "application/json; charset=UTF-8",
                JSON_READ_TIMEOUT_MS,
                false,
                out -> out.write(payload),
                ru);
    }

    /**
     * 5-rung end-to-end TLS execution ladder directly to api.telegram.org:
     * 1. Local ColgramDpiBypass SOCKS5 (127.0.0.1:activePort)
     * 2. Active user-selected SOCKS5 proxy (type==0, !localDpi, !autoSelected)
     * 3. ColgramEndpoints.frontProxy() loopback CONNECT front over live probed api.telegram.org IPv4
     * 4. DoH-pinned direct IPv4 via ColgramDohResolver + ColgramPinnedConnection (when strict/maxAnon OFF)
     * 5. Plain Proxy.NO_PROXY fallback (when strict/maxAnon OFF)
     */
    private static ColgramBotApiPayload.ApiResponse executeWith5Rungs(
            String urlStr,
            String method,
            String contentType,
            int readTimeoutMs,
            boolean chunkedUpload,
            BodyWriter writer,
            boolean ru) throws IOException {
        URL url = new URL(urlStr);
        if (!"https".equalsIgnoreCase(url.getProtocol())
                || !BOT_API_HOST.equalsIgnoreCase(url.getHost())) {
            throw new IOException("Bot API client only permits HTTPS to " + BOT_API_HOST);
        }

        List<String> attempts = new ArrayList<>();

        // Rung 1: Local DPI bypass listener (HTTP CONNECT -> SOCKS5 NO_AUTH ATYP=3 DOMAIN so OkHttp
        // never stalls 8s resolving api.telegram.org via poisoned system DNS or black-holed IPv6)
        if (ColgramDpiBypass.isBound() && ColgramDpiBypass.activePort() > 0) {
            int dpiPort = ColgramDpiBypass.activePort();
            try {
                return performHttpsViaAuthSocksBridge(
                        url, "127.0.0.1", dpiPort, null, null,
                        method, contentType, readTimeoutMs, chunkedUpload, writer, ru);
            } catch (Throwable t) {
                attempts.add("DPI(127.0.0.1:" + dpiPort + "): " + safeReason(t));
            }
        }

        // Rung 2: Explicit user-selected SOCKS5 proxy (never auto-harvested public proxies)
        ColgramProxyManager.ProxyItem active = ColgramProxyManager.getCurrentActiveProxy();
        if (isExplicitUserSocks(active)) {
            String host = active.effectiveHost();
            int port = active.effectivePort();
            if (host != null && !host.isEmpty() && port > 0) {
                boolean useAuth = active.user != null && !active.user.isEmpty() && active.chainPort <= 0;
                String socksUser = useAuth ? active.user : null;
                String socksPass = useAuth ? active.password : null;
                try {
                    return performHttpsViaAuthSocksBridge(
                            url, host, port, socksUser, socksPass,
                            method, contentType, readTimeoutMs, chunkedUpload, writer, ru);
                } catch (Throwable t) {
                    attempts.add((useAuth ? "SOCKS5-Auth: " : "SOCKS5: ") + safeReason(t));
                }
            }
        }

        // Rung 3: ColgramEndpoints.frontProxy() — TCP-probed api.telegram.org IPv4 w/ real SNI + cert verification
        Proxy frontProxy = ColgramEndpoints.frontProxy();
        if (frontProxy != null) {
            try {
                ColgramBotApiPayload.ApiResponse resp = performHttpsRequest(
                        url, frontProxy, null, method, contentType,
                        readTimeoutMs, chunkedUpload, writer, ru);
                ColgramEndpoints.noteSuccess(BOT_API_HOST, BOT_API_PORT);
                return resp;
            } catch (Throwable t) {
                if (isCertificateMismatch(t)) {
                    ColgramEndpoints.parkCurrent(BOT_API_HOST, BOT_API_PORT);
                } else {
                    ColgramEndpoints.noteFailure(BOT_API_HOST, BOT_API_PORT);
                }
                attempts.add("Front: " + safeReason(t));
            }
        }

        // Rungs 4 & 5: Direct DoH-pinned IPv4 and plain NO_PROXY only when strict security & max anonymity are OFF
        boolean directAllowed = !ColgramConfig.isMaxAnonymityEnabled()
                && !ColgramConfig.isStrictProxySecurityEnabled();
        if (directAllowed) {
            // Rung 4: DoH-pinned direct IPv4
            try {
                InetAddress dohAddr = ColgramDohResolver.resolveOrNull(BOT_API_HOST);
                if (dohAddr != null) {
                    return performHttpsRequest(url, Proxy.NO_PROXY, dohAddr, method, contentType,
                            readTimeoutMs, chunkedUpload, writer, ru);
                }
            } catch (Throwable t) {
                attempts.add("DoH-Pin: " + safeReason(t));
            }

            // Rung 5: Plain direct NO_PROXY fallback
            try {
                return performHttpsRequest(url, Proxy.NO_PROXY, null, method, contentType,
                        readTimeoutMs, chunkedUpload, writer, ru);
            } catch (Throwable t) {
                attempts.add("Direct: " + safeReason(t));
            }
        } else if (attempts.isEmpty()) {
            attempts.add(ru
                    ? "Строгий режим: включите встроенный DPI-обход или выберите SOCKS5-прокси"
                    : "Strict security active: enable DPI bypass or select a SOCKS5 proxy");
        }

        String summary = ColgramBotApiPayload.redactBotToken(joinAttempts(attempts));
        Log.w(TAG, "Bot API request failed across rungs: " + summary);
        throw new IOException(ru
                ? "Не удалось подключиться к Bot API: " + summary
                : "Bot API connection failed: " + summary);
    }

    private static boolean isExplicitUserSocks(ColgramProxyManager.ProxyItem item) {
        return item != null
                && item.type == 0
                && !item.isLocalDpi()
                && !item.autoSelected;
    }

    private static ColgramBotApiPayload.ApiResponse performHttpsViaAuthSocksBridge(
            URL url,
            String socksHost,
            int socksPort,
            String socksUser,
            String socksPass,
            String method,
            String contentType,
            int readTimeoutMs,
            boolean chunkedUpload,
            BodyWriter writer,
            boolean ru) throws IOException {
        try (ServerSocket bridge = new ServerSocket()) {
            bridge.setReuseAddress(true);
            bridge.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 4);
            bridge.setSoTimeout(CONNECT_TIMEOUT_MS + 1000);
            final int localPort = bridge.getLocalPort();
            Thread relayThread = new Thread(() -> runSingleConnectBridge(
                    bridge, socksHost, socksPort, socksUser, socksPass, readTimeoutMs),
                    "colgram-bot-socks-bridge");
            relayThread.setDaemon(true);
            relayThread.start();
            Proxy bridgeProxy = new Proxy(Proxy.Type.HTTP,
                    new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), localPort));
            return performHttpsRequest(url, bridgeProxy, null, method, contentType,
                    readTimeoutMs, chunkedUpload, writer, true, ru);
        }
    }

    private static void runSingleConnectBridge(
            ServerSocket bridge,
            String socksHost,
            int socksPort,
            String socksUser,
            String socksPass,
            int readTimeoutMs) {
        try (Socket client = bridge.accept();
             Socket upstream = new Socket()) {
            client.setSoTimeout(readTimeoutMs);
            InputStream cIn = client.getInputStream();
            OutputStream cOut = client.getOutputStream();
            String firstLine = readHttpHeaderLine(cIn);
            if (firstLine == null || !firstLine.startsWith("CONNECT ")) {
                cOut.write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            while (true) {
                String hdr = readHttpHeaderLine(cIn);
                if (hdr == null || hdr.isEmpty()) break;
            }
            upstream.setTcpNoDelay(true);
            android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
            if (sysVpn != null && !ColgramDohResolver.isLoopbackHost(socksHost) && !sysVpn.protect(upstream)) {
                cOut.write("HTTP/1.1 502 Bad Gateway\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            InetSocketAddress socksAddr = resolveSocksEndpoint(socksHost, socksPort);
            upstream.connect(socksAddr, CONNECT_TIMEOUT_MS);
            upstream.setSoTimeout(readTimeoutMs);
            if (!ColgramSocks5Codec.requestConnectHost(
                    upstream.getOutputStream(), upstream.getInputStream(),
                    BOT_API_HOST, BOT_API_PORT, socksUser, socksPass)) {
                cOut.write("HTTP/1.1 502 Bad Gateway\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            cOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            cOut.flush();

            Thread pump = new Thread(() -> copyStreamQuietly(cIn, upstream), "colgram-bot-socks-up");
            pump.setDaemon(true);
            pump.start();
            copyStreamQuietly(upstream.getInputStream(), client);
        } catch (Throwable ignored) {
        }
    }

    private static InetSocketAddress resolveSocksEndpoint(String socksHost, int socksPort) throws IOException {
        String clean = socksHost == null ? "" : socksHost.trim();
        if ("127.0.0.1".equals(clean) || "localhost".equalsIgnoreCase(clean)) {
            return new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), socksPort);
        }
        if (ColgramDohResolver.isIpLiteral(clean)) {
            return new InetSocketAddress(InetAddress.getByName(clean), socksPort);
        }
        InetAddress dohAddr = ColgramDohResolver.resolveOrNull(clean);
        if (dohAddr != null) {
            return new InetSocketAddress(dohAddr, socksPort);
        }
        if (ColgramConfig.isStrictProxySecurityEnabled() || ColgramConfig.isMaxAnonymityEnabled()) {
            throw new IOException("DoH could not resolve SOCKS host under strict security");
        }
        return new InetSocketAddress(clean, socksPort);
    }

    private static void copyStreamQuietly(InputStream in, Socket dst) {
        try {
            OutputStream out = dst.getOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            }
            try { dst.shutdownOutput(); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {
        }
    }

    private static String readHttpHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
            if (baos.size() > 4096) throw new IOException("header line too long");
        }
        if (b == -1 && baos.size() == 0) return null;
        return baos.toString(StandardCharsets.US_ASCII.name());
    }

    private static ColgramBotApiPayload.ApiResponse performHttpsRequest(
            URL url,
            Proxy proxy,
            InetAddress pinnedAddress,
            String method,
            String contentType,
            int readTimeoutMs,
            boolean chunkedUpload,
            BodyWriter writer,
            boolean ru) throws IOException {
        return performHttpsRequest(url, proxy, pinnedAddress, method, contentType,
                readTimeoutMs, chunkedUpload, writer, false, ru);
    }

    private static ColgramBotApiPayload.ApiResponse performHttpsRequest(
            URL url,
            Proxy proxy,
            InetAddress pinnedAddress,
            String method,
            String contentType,
            int readTimeoutMs,
            boolean chunkedUpload,
            BodyWriter writer,
            boolean closeConnection,
            boolean ru) throws IOException {
        Proxy effectiveProxy = proxy == null ? Proxy.NO_PROXY : proxy;
        HttpsURLConnection conn;
        if (pinnedAddress != null || effectiveProxy.type() == Proxy.Type.SOCKS) {
            conn = (HttpsURLConnection) url.openConnection(effectiveProxy);
            conn = ColgramPinnedConnection.create(conn, url, pinnedAddress, effectiveProxy);
        } else {
            conn = (HttpsURLConnection) ColgramDohResolver.openProtectedHttpConnection(
                    url, effectiveProxy, null, CONNECT_TIMEOUT_MS, readTimeoutMs);
            conn.setSSLSocketFactory(wrapTlsHardening(conn.getSSLSocketFactory()));
        }
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestMethod(method);

        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", ColgramPolymorphicStealth.pickBrowserUserAgent());
            if (closeConnection) {
                conn.setRequestProperty("Connection", "close");
            }
            if (writer != null) {
                conn.setDoOutput(true);
                if (contentType != null) {
                    conn.setRequestProperty("Content-Type", contentType);
                }
                if (chunkedUpload) {
                    conn.setChunkedStreamingMode(UPLOAD_CHUNK_BYTES);
                }
                try (OutputStream out = conn.getOutputStream()) {
                    writer.write(out);
                }
            }
            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String body = readBoundedResponse(stream);
            return ColgramBotApiPayload.parseResponse(code, body, ru);
        } finally {
            conn.disconnect();
        }
    }

    private static SSLSocketFactory wrapTlsHardening(final SSLSocketFactory base) {
        if (base == null) return null;
        return new SSLSocketFactory() {
            @Override public String[] getDefaultCipherSuites() { return base.getDefaultCipherSuites(); }
            @Override public String[] getSupportedCipherSuites() { return base.getSupportedCipherSuites(); }

            @Override
            public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
                return harden(base.createSocket(s, host, port, autoClose));
            }

            @Override
            public Socket createSocket(String host, int port) throws IOException {
                return harden(base.createSocket(host, port));
            }

            @Override
            public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
                return harden(base.createSocket(host, port, localHost, localPort));
            }

            @Override
            public Socket createSocket(InetAddress host, int port) throws IOException {
                return harden(base.createSocket(host, port));
            }

            @Override
            public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
                return harden(base.createSocket(address, port, localAddress, localPort));
            }

            private Socket harden(Socket s) {
                if (s instanceof SSLSocket) {
                    ColgramDohResolver.hardenTlsSocket((SSLSocket) s);
                }
                return s;
            }
        };
    }

    private static String readBoundedResponse(InputStream stream) throws IOException {
        if (stream == null) return "";
        try (InputStream in = stream;
             ByteArrayOutputStream baos = new ByteArrayOutputStream(1024)) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                int take = Math.min(n, MAX_RESPONSE_BYTES - total);
                if (take > 0) {
                    baos.write(buf, 0, take);
                    total += take;
                }
                if (total >= MAX_RESPONSE_BYTES) break;
            }
            return baos.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static boolean isCertificateMismatch(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 8) {
            if (cur instanceof SSLHandshakeException
                    || cur instanceof SSLPeerUnverifiedException
                    || cur instanceof CertPathValidatorException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String safeReason(Throwable t) {
        if (t == null) return "unknown";
        String msg = t.getMessage();
        String base = (msg == null || msg.trim().isEmpty())
                ? t.getClass().getSimpleName()
                : (t.getClass().getSimpleName() + ": " + msg.trim());
        return ColgramBotApiPayload.redactBotToken(base);
    }

    private static String joinAttempts(List<String> attempts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < attempts.size(); i++) {
            if (i > 0) sb.append("; ");
            sb.append(attempts.get(i));
        }
        return sb.toString();
    }
}

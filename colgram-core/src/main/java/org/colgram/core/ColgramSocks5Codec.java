package org.colgram.core;

import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exact byte reads for SOCKS5 fields carried over a TCP stream. */
final class ColgramSocks5Codec {
    private static final int ANDROID_SDK_INT = detectAndroidSdkInt();
    private static final String[] OWNER_FIELD_NAMES = {"socket", "parent", "this$0"};
    private static final AtomicBoolean PLATFORM_STREAM_REFLECTION_BLOCKED =
            new AtomicBoolean(ANDROID_SDK_INT >= 28);
    private static final AtomicBoolean STREAM_REFLECTION_BLOCKED = new AtomicBoolean(false);

    private ColgramSocks5Codec() {
    }

    private static int detectAndroidSdkInt() {
        try {
            Class<?> buildVersion = Class.forName("android.os.Build$VERSION");
            Field sdkInt = buildVersion.getField("SDK_INT");
            return sdkInt.getInt(null);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean isPlatformClass(String name) {
        return name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("sun.")
                || name.startsWith("jdk.")
                || name.startsWith("libcore.")
                || name.startsWith("android.")
                || name.startsWith("com.android.");
    }

    /** True when {@code host} names loopback ({@code 127.0.0.1}, {@code ::1}, {@code localhost}). */
    static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String h = host.trim();
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1).trim();
        }
        return "127.0.0.1".equals(h)
                || "::1".equals(h)
                || "0:0:0:0:0:0:0:1".equals(h)
                || "localhost".equalsIgnoreCase(h)
                || h.startsWith("127.");
    }

    static boolean isLoopbackAddress(InetAddress addr) {
        return addr != null && addr.isLoopbackAddress();
    }

    static boolean isLoopbackSocket(Socket socket) {
        if (socket == null) return false;
        try {
            return isLoopbackAddress(socket.getInetAddress());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isLoopbackTargetBytes(byte[] target) {
        if (target == null) return false;
        if (target.length == 4) {
            return (target[0] & 0xFF) == 127;
        }
        if (target.length == 16) {
            for (int i = 0; i < 15; i++) {
                if (target[i] != 0) return false;
            }
            return target[15] == 1;
        }
        return false;
    }

    /** Marker wrapper so callers can tag a loopback {@link OutputStream} with zero reflection overhead. */
    static final class LoopbackFastOutputStream extends FilterOutputStream {
        LoopbackFastOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
        }
    }

    static OutputStream wrapLoopback(OutputStream out) {
        if (out == null || out instanceof LoopbackFastOutputStream) return out;
        return new LoopbackFastOutputStream(out);
    }

    /**
     * Best-effort detection of a loopback-backed {@link OutputStream} ({@code 127.0.0.1} / {@code ::1}).
     * Succeeds directly on {@link LoopbackFastOutputStream} without reflection, skips blocked
     * platform/JDK stream fields (e.g. {@code java.net.SocketOutputStream.socket} on Android 9+),
     * and fails safely to {@code false} without retrying once reflection is denied.
     */
    static boolean isLoopbackOutputStream(OutputStream output) {
        if (output == null) return false;
        if (output instanceof LoopbackFastOutputStream) return true;
        if (output instanceof java.io.ByteArrayOutputStream) return false;
        if (STREAM_REFLECTION_BLOCKED.get()) return false;
        boolean skipPlatform = PLATFORM_STREAM_REFLECTION_BLOCKED.get();
        Class<?> cls = output.getClass();
        boolean startedOnPlatform = isPlatformClass(cls.getName());
        if (skipPlatform && startedOnPlatform) return false;
        try {
            while (cls != null && cls != Object.class) {
                String clsName = cls.getName();
                boolean onPlatform = isPlatformClass(clsName);
                if (skipPlatform && onPlatform) {
                    return false;
                }
                for (String fieldName : OWNER_FIELD_NAMES) {
                    try {
                        Field f = cls.getDeclaredField(fieldName);
                        f.setAccessible(true);
                        Object owner = f.get(output);
                        if (owner instanceof Socket) {
                            return isLoopbackSocket((Socket) owner);
                        }
                    } catch (NoSuchFieldException ignored) {
                        if (onPlatform && "socket".equals(fieldName)) {
                            // ART reports blocked hidden fields as NoSuchFieldException.
                            PLATFORM_STREAM_REFLECTION_BLOCKED.set(true);
                            return false;
                        }
                    }
                }
                cls = cls.getSuperclass();
            }
        } catch (Throwable ignored) {
            if (startedOnPlatform) {
                PLATFORM_STREAM_REFLECTION_BLOCKED.set(true);
            } else {
                STREAM_REFLECTION_BLOCKED.set(true);
            }
        }
        return false;
    }

    static int readByte(InputStream input) throws IOException {
        int value = input.read();
        if (value < 0) {
            throw new EOFException("incomplete SOCKS5 request");
        }
        return value;
    }

    static byte[] readFully(InputStream input, int length) throws IOException {
        if (length < 0) {
            throw new IllegalArgumentException("length must not be negative");
        }
        byte[] result = new byte[length];
        int offset = 0;
        while (offset < length) {
            int count = input.read(result, offset, length - offset);
            if (count < 0) {
                throw new EOFException("incomplete SOCKS5 field");
            }
            if (count == 0) {
                result[offset++] = (byte) readByte(input);
            } else {
                offset += count;
            }
        }
        return result;
    }

    interface ByteReader { int next() throws IOException; }

    /**
     * Writes a SOCKS5/HTTP CONNECT control payload in small TCP segments (with {@code TCP_NODELAY}
     * enabled on the socket) so carrier TSPU DPI (e.g. MegaFon/Yota LTE) cannot match
     * {@code 05 01 00 01 <149.154.*|91.108.*>} or plaintext hostnames inside a single TCP segment.
     * On loopback ({@code 127.0.0.1} / {@code ::1}), skips 2-byte chunking and inter-chunk pacing,
     * emitting the entire buffer in a single clean {@code write()}.
     */
    static void writeSegmented(OutputStream output, byte[] data, int headChunkBytes, long gapMs)
            throws IOException {
        writeSegmented(output, data, headChunkBytes, gapMs, isLoopbackOutputStream(output));
    }

    static void writeSegmented(OutputStream output, byte[] data, int headChunkBytes, long gapMs,
                               boolean loopback) throws IOException {
        if (data == null || data.length == 0) return;
        if (loopback || output instanceof LoopbackFastOutputStream) {
            output.write(data);
            output.flush();
            return;
        }
        boolean realStream = !(output instanceof java.io.ByteArrayOutputStream);
        int chunk = Math.max(1, headChunkBytes);
        for (int off = 0; off < data.length; ) {
            int stepSize = (chunk <= 2) ? chunk : (off < 12 ? chunk : Math.max(chunk, 4));
            int step = Math.min(stepSize, data.length - off);
            output.write(data, off, step);
            output.flush();
            off += step;
            // Yield ~2ms only on the leading SOCKS5 header bytes for real external sockets so the OS kernel
            // never coalesces 05 01 00 01 <IP> into a single TSPU-matchable TCP segment.
            if (realStream && gapMs > 0L && off < data.length && off <= 4) {
                java.util.concurrent.locks.LockSupport.parkNanos(gapMs * 1_000_000L);
            }
        }
    }

    /**
     * Writes an HTTP/1.1 {@code CONNECT} request segmented right across the target host/IP in both
     * the request line and the {@code Host:} header so TSPU DPI cannot match the target address in
     * one TCP segment (or as a single write on loopback).
     */
    static void writeHttpConnectSegmented(OutputStream output, String targetHost, int targetPort,
                                          String username, String password) throws IOException {
        writeHttpConnectSegmented(output, targetHost, targetPort, username, password,
                isLoopbackOutputStream(output));
    }

    static void writeHttpConnectSegmented(OutputStream output, String targetHost, int targetPort,
                                          String username, String password, boolean loopback)
            throws IOException {
        String cleanHost = targetHost.trim();
        String authority = (cleanHost.indexOf(':') >= 0 && !cleanHost.startsWith("["))
                ? "[" + cleanHost + "]:" + targetPort
                : cleanHost + ":" + targetPort;
        StringBuilder req = new StringBuilder(160);
        req.append("CONNECT ").append(authority).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(authority).append("\r\n");
        req.append("User-Agent: ").append(ColgramPolymorphicStealth.pickBrowserUserAgent()).append("\r\n");
        req.append("Proxy-Connection: Keep-Alive\r\n");
        if (username != null && !username.isEmpty()) {
            String creds = username + ":" + (password == null ? "" : password);
            req.append("Proxy-Authorization: Basic ")
                    .append(encodeAsciiBase64(creds.getBytes("UTF-8")))
                    .append("\r\n");
        }
        req.append("\r\n");
        byte[] bytes = req.toString().getBytes("ISO-8859-1");
        if (loopback || output instanceof LoopbackFastOutputStream) {
            output.write(bytes);
            output.flush();
            return;
        }
        int hostMid = Math.max(1, cleanHost.length() / 2);
        String prefix = cleanHost.substring(0, hostMid);
        String full = req.toString();
        int cut1 = full.indexOf(prefix);
        int cut2 = cut1 >= 0 ? full.indexOf(prefix, cut1 + prefix.length()) : -1;
        int split1 = cut1 >= 0 ? cut1 + prefix.length() : Math.min(bytes.length - 1, 10);
        int split2 = cut2 >= 0 ? cut2 + prefix.length() : -1;

        int pos = 0;
        int[] cuts = split2 > split1 ? new int[]{split1, split2, bytes.length}
                : new int[]{split1, bytes.length};
        for (int i = 0; i < cuts.length; i++) {
            int end = Math.min(bytes.length, cuts[i]);
            if (end > pos) {
                output.write(bytes, pos, end - pos);
                output.flush();
                pos = end;
            }
        }
    }

    private static String encodeAsciiBase64(byte[] data) {
        final char[] alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
        StringBuilder out = new StringBuilder(((data.length + 2) / 3) * 4);
        for (int i = 0; i < data.length; i += 3) {
            int b0 = data[i] & 0xFF;
            int b1 = (i + 1 < data.length) ? (data[i + 1] & 0xFF) : 0;
            int b2 = (i + 2 < data.length) ? (data[i + 2] & 0xFF) : 0;
            out.append(alphabet[b0 >>> 2]);
            out.append(alphabet[((b0 & 0x03) << 4) | (b1 >>> 4)]);
            out.append(i + 1 < data.length ? alphabet[((b1 & 0x0F) << 2) | (b2 >>> 6)] : '=');
            out.append(i + 2 < data.length ? alphabet[b2 & 0x3F] : '=');
        }
        return out.toString();
    }

    /** SOCKS5 CONNECT only (single clean write on loopback; segmented on external relays). */
    static boolean requestConnect(OutputStream output, ByteReader input, byte[] target, int port) throws IOException {
        boolean loopback = isLoopbackOutputStream(output) || isLoopbackTargetBytes(target);
        return requestConnect(output, input, target, port, loopback);
    }

    static boolean requestConnect(Socket socket, byte[] target, int port) throws IOException {
        if (socket == null) return false;
        boolean loopback = isLoopbackSocket(socket) || isLoopbackTargetBytes(target);
        InputStream in = socket.getInputStream();
        return requestConnect(socket.getOutputStream(), in::read, target, port, loopback);
    }

    static boolean requestConnect(OutputStream output, ByteReader input, byte[] target, int port,
                                  boolean loopback) throws IOException {
        if ((target.length != 4 && target.length != 16) || port < 1 || port > 65535) return false;
        byte[] req = new byte[4 + target.length + 2];
        req[0] = 5;
        req[1] = 1;
        req[2] = 0;
        req[3] = (byte) (target.length == 4 ? 1 : 4);
        System.arraycopy(target, 0, req, 4, target.length);
        req[4 + target.length] = (byte) (port >>> 8);
        req[5 + target.length] = (byte) port;
        if (loopback || output instanceof LoopbackFastOutputStream) {
            output.write(req);
            output.flush();
        } else {
            writeSegmented(output, req, 2, 2L, false);
        }
        if (input.next() != 5 || input.next() != 0 || input.next() != 0) return false;
        int type = input.next();
        int addressLength = type == 1 ? 4 : type == 4 ? 16 : type == 3 ? input.next() : -1;
        if (addressLength < 1) return false;
        for (int i = 0; i < addressLength + 2; i++) if (input.next() < 0) return false;
        return true;
    }

    /**
     * Full RFC 1928 SOCKS5 CONNECT handshake (IPv4 ATYP=1, IPv6 ATYP=4, domain ATYP=3) with
     * optional RFC 1929 auth. Skips segmented chunking/delay on loopback sockets.
     */
    static boolean requestConnectHost(Socket socket, String host, int port,
                                      String username, String password) throws IOException {
        if (socket == null) return false;
        return requestConnectHost(socket.getOutputStream(), socket.getInputStream(),
                host, port, username, password, isLoopbackSocket(socket));
    }

    static boolean requestConnectHost(OutputStream output, InputStream input, String host, int port,
                                      String username, String password) throws IOException {
        return requestConnectHost(output, input, host, port, username, password,
                isLoopbackOutputStream(output));
    }

    static boolean requestConnectHost(OutputStream output, InputStream input, String host, int port,
                                      String username, String password, boolean loopback) throws IOException {
        if (host == null || host.isEmpty() || port < 1 || port > 65535) return false;
        boolean fastLoopback = loopback || output instanceof LoopbackFastOutputStream;
        boolean hasUser = username != null && !username.isEmpty();
        if (hasUser) {
            output.write(new byte[]{5, 2, 0, 2});
        } else {
            output.write(new byte[]{5, 1, 0});
        }
        output.flush();
        int ver = readByte(input);
        int method = readByte(input);
        if (ver != 5) return false;
        if (method == 2) {
            if (!hasUser) return false;
            byte[] userBytes = username.getBytes("UTF-8");
            byte[] passBytes = (password == null ? "" : password).getBytes("UTF-8");
            if (userBytes.length > 255 || passBytes.length > 255) return false;
            byte[] auth = new byte[3 + userBytes.length + passBytes.length];
            auth[0] = 1;
            auth[1] = (byte) userBytes.length;
            System.arraycopy(userBytes, 0, auth, 2, userBytes.length);
            auth[2 + userBytes.length] = (byte) passBytes.length;
            System.arraycopy(passBytes, 0, auth, 3 + userBytes.length, passBytes.length);
            output.write(auth);
            output.flush();
            if (readByte(input) != 1 || readByte(input) != 0) return false;
        } else if (method != 0) {
            return false;
        }
        String cleanHost = host.trim();
        if (cleanHost.startsWith("[") && cleanHost.endsWith("]") && cleanHost.length() > 2) {
            cleanHost = cleanHost.substring(1, cleanHost.length() - 1);
        }
        byte[] ipv4 = parseIpv4(cleanHost);
        if (ipv4 != null) {
            return requestConnect(output, input::read, ipv4, port,
                    fastLoopback || isLoopbackTargetBytes(ipv4));
        }
        byte[] ipv6 = parseIpv6(cleanHost);
        if (ipv6 != null) {
            return requestConnect(output, input::read, ipv6, port,
                    fastLoopback || isLoopbackTargetBytes(ipv6));
        }
        return requestDomainConnectAfterAuth(output, input, cleanHost, port,
                fastLoopback || isLoopbackHost(cleanHost));
    }

    /** Sends SOCKS5 CONNECT (ATYP=0x03 domain) after method greeting/auth has succeeded. */
    static boolean requestDomainConnectAfterAuth(OutputStream output, InputStream input,
                                                 String cleanHost, int port) throws IOException {
        return requestDomainConnectAfterAuth(output, input, cleanHost, port,
                isLoopbackOutputStream(output) || isLoopbackHost(cleanHost));
    }

    static boolean requestDomainConnectAfterAuth(OutputStream output, InputStream input,
                                                 String cleanHost, int port, boolean loopback) throws IOException {
        if (cleanHost == null || cleanHost.isEmpty() || port < 1 || port > 65535) return false;
        byte[] hostBytes = cleanHost.getBytes("UTF-8");
        if (hostBytes.length == 0 || hostBytes.length > 255) return false;
        byte[] req = new byte[5 + hostBytes.length + 2];
        req[0] = 5;
        req[1] = 1;
        req[2] = 0;
        req[3] = 3;
        req[4] = (byte) hostBytes.length;
        System.arraycopy(hostBytes, 0, req, 5, hostBytes.length);
        req[5 + hostBytes.length] = (byte) (port >>> 8);
        req[6 + hostBytes.length] = (byte) port;
        if (loopback || output instanceof LoopbackFastOutputStream) {
            output.write(req);
            output.flush();
        } else {
            writeSegmented(output, req, 2, 0L, false);
        }
        if (readByte(input) != 5 || readByte(input) != 0 || readByte(input) != 0) return false;
        int type = readByte(input);
        int addressLength = type == 1 ? 4 : type == 4 ? 16 : type == 3 ? readByte(input) : -1;
        if (addressLength < 1) return false;
        readFully(input, addressLength + 2);
        return true;
    }

    private static byte[] parseIpv6(String host) {
        if (host == null || host.indexOf(':') < 0) return null;
        if (!ColgramDohResolver.isIpLiteral(host)) return null;
        try {
            byte[] raw = java.net.InetAddress.getByName(host).getAddress();
            return (raw != null && raw.length == 16) ? raw : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] parseIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) return null;
            int val = 0;
            for (int c = 0; c < parts[i].length(); c++) {
                char ch = parts[i].charAt(c);
                if (ch < '0' || ch > '9') return null;
                val = val * 10 + (ch - '0');
            }
            if (val > 255) return null;
            bytes[i] = (byte) val;
        }
        return bytes;
    }
}

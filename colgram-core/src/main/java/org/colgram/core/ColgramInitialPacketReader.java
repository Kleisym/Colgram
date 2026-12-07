package org.colgram.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;

/** Coalesces a bounded prefix of the first outbound packet before applying TCP desync. */
public final class ColgramInitialPacketReader {
    private ColgramInitialPacketReader() {}

    public static byte[] readPrefix(Socket socket, int maxBytes, int timeoutMs) throws IOException {
        if (socket == null || maxBytes <= 0) return new byte[0];
        final int previousTimeout = socket.getSoTimeout();
        final long deadlineNanos = System.nanoTime() + Math.max(1, timeoutMs) * 1_000_000L;
        final InputStream input = socket.getInputStream();
        final ByteArrayOutputStream prefix = new ByteArrayOutputStream(Math.min(maxBytes, 512));
        final byte[] chunk = new byte[Math.min(maxBytes, 2048)];
        try {
            while (prefix.size() < maxBytes) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) break;
                int remainingMs = (int) Math.max(1L, Math.min(Integer.MAX_VALUE,
                        (remainingNanos + 999_999L) / 1_000_000L));
                socket.setSoTimeout(remainingMs);
                int count = input.read(chunk, 0, Math.min(chunk.length, maxBytes - prefix.size()));
                if (count < 0) break;
                if (count > 0) prefix.write(chunk, 0, count);
            }
        } catch (SocketTimeoutException idle) {
            // Send the bytes that arrived before the bounded coalescing window elapsed.
        } finally {
            socket.setSoTimeout(previousTimeout);
        }
        return prefix.toByteArray();
    }

    /**
     * Reads the initial client payload cleanly: returns immediately once a complete TLS
     * ClientHello record (even for ~1800-2100B Post-Quantum X25519MLKEM768 hellos), complete
     * SOCKS5 greeting/auth/CONNECT frame, HTTP header block, or >=64B MTProto init arrives,
     * while staying strictly time-bounded for non-TLS or server-speaks-first protocols.
     */
    public static byte[] readInitialPacket(Socket socket, int firstCap, int maxTlsBytes,
                                           int firstTimeoutMs, int tlsRestTimeoutMs) throws IOException {
        return readInitialPacket(socket, firstCap, maxTlsBytes, firstTimeoutMs, tlsRestTimeoutMs, 0);
    }

    public static byte[] readInitialPacket(Socket socket, int firstCap, int maxTlsBytes,
                                           int firstTimeoutMs, int tlsRestTimeoutMs,
                                           int nonTlsShortIdleMs) throws IOException {
        if (socket == null || firstCap <= 0) return new byte[0];
        final int previousTimeout = socket.getSoTimeout();
        final InputStream input = socket.getInputStream();
        final int hardMax = Math.max(firstCap, maxTlsBytes);
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(Math.min(firstCap, 2048));
        final byte[] chunk = new byte[Math.min(hardMax, 2048)];
        int targetLen = firstCap;
        boolean tlsTargetLocked = false;
        long deadlineNanos = System.nanoTime() + Math.max(1, firstTimeoutMs) * 1_000_000L;
        try {
            while (buf.size() < targetLen) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) break;
                int remainingMs = (int) Math.max(1L, Math.min(Integer.MAX_VALUE,
                        (remainingNanos + 999_999L) / 1_000_000L));
                socket.setSoTimeout(remainingMs);
                int toRead = Math.min(chunk.length, targetLen - buf.size());
                int count = input.read(chunk, 0, toRead);
                if (count < 0) break;
                if (count > 0) {
                    buf.write(chunk, 0, count);
                    if (!tlsTargetLocked) {
                        byte[] snap = buf.toByteArray();
                        int size = snap.length;
                        if (isCompleteSocks5Frame(snap, size)) {
                            break;
                        }
                        if (size >= 11) {
                            int expected = ColgramTlsMimic.expectedClientHelloLength(snap, size);
                            if (expected > 0) {
                                tlsTargetLocked = true;
                                targetLen = Math.min(expected, hardMax);
                                if (size >= targetLen) break;
                                long extended = System.nanoTime() + Math.max(1, tlsRestTimeoutMs) * 1_000_000L;
                                if (extended > deadlineNanos) deadlineNanos = extended;
                            } else if (size >= 64 || (size >= 16 && containsHttpHeaderEnd(snap))) {
                                // Non-TLS protocol (e.g. 64B MTProto obfuscated2 init or HTTP GET):
                                // do not stall waiting for extra bytes after the initial write.
                                break;
                            }
                        }
                        if (!tlsTargetLocked && nonTlsShortIdleMs > 0 && size > 0) {
                            boolean mayBeTlsPrefix = (snap[0] == 0x16)
                                    && (size == 1 || snap[1] == 0x03);
                            if (!mayBeTlsPrefix) {
                                long shortDeadline = System.nanoTime()
                                        + Math.max(1, nonTlsShortIdleMs) * 1_000_000L;
                                if (shortDeadline < deadlineNanos) {
                                    deadlineNanos = shortDeadline;
                                }
                            }
                        }
                    }
                }
            }
        } catch (SocketTimeoutException idle) {
            // Normal for server-speaks-first protocols or short initial payloads.
        } finally {
            socket.setSoTimeout(previousTimeout);
        }
        return buf.toByteArray();
    }

    /**
     * Recognizes complete RFC 1928 SOCKS5 Greeting / Request (CONNECT) and RFC 1929
     * username/password auth frames so local DPI bypass never stalls on short SOCKS5 handshakes.
     */
    static boolean isCompleteSocks5Frame(byte[] b, int len) {
        if (b == null || len < 3) return false;
        int v = b[0] & 0xFF;
        if (v == 0x05) {
            // Check SOCKS5 CONNECT Request (05 01 00 ATYP ...) before Greeting so a fragmented
            // CONNECT starting with 05 01 00 is never mistaken for a 3-byte Greeting.
            if (len >= 4 && b[1] == 0x01 && b[2] == 0x00) {
                int atyp = b[3] & 0xFF;
                if (atyp == 0x01) {
                    return len >= 10;
                }
                if (atyp == 0x03) {
                    if (len < 5) return false;
                    int dlen = b[4] & 0xFF;
                    return dlen > 0 && len >= 7 + dlen;
                }
                if (atyp == 0x04) {
                    return len >= 22;
                }
            }
            // SOCKS5 Greeting: [0x05, nmethods (1..8), m1..mn]
            int nmethods = b[1] & 0xFF;
            if (nmethods >= 1 && nmethods <= 8 && len >= 2 + nmethods) {
                if (nmethods == 1 && len >= 4 && b[2] == 0x00) {
                    int atyp = b[3] & 0xFF;
                    if (atyp == 0x01 || atyp == 0x03 || atyp == 0x04) {
                        return false;
                    }
                }
                return true;
            }
            return false;
        }
        if (v == 0x01) {
            // SOCKS5 RFC 1929 username/password auth: [0x01, ulen, uname..., plen, passwd...]
            int ulen = b[1] & 0xFF;
            if (len >= 2 + ulen + 1) {
                int plen = b[2 + ulen] & 0xFF;
                return len >= 3 + ulen + plen;
            }
            return false;
        }
        return false;
    }

    private static boolean containsHttpHeaderEnd(byte[] data) {
        if (data == null || data.length < 4) return false;
        for (int i = 0; i <= data.length - 4; i++) {
            if (data[i] == '\r' && data[i + 1] == '\n'
                    && data[i + 2] == '\r' && data[i + 3] == '\n') {
                return true;
            }
        }
        return false;
    }
}

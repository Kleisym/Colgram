package org.colgram.core;

import java.util.Arrays;

/**
 * Pure-Java RFC 4648 Base64 and Base64URL codec.
 * Zero dependency on java.util.Base64 (API 26+) or android.util.Base64,
 * ensuring identical behavior on Android 7.0+ (minSdk 24) and host JVM tests.
 */
public final class ColgramBase64 {

    private static final char[] STD_ENC =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final char[] URL_ENC =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();

    private static final int[] STD_DEC = new int[128];
    private static final int[] URL_DEC = new int[128];

    static {
        Arrays.fill(STD_DEC, -1);
        Arrays.fill(URL_DEC, -1);
        for (int i = 0; i < STD_ENC.length; i++) {
            STD_DEC[STD_ENC[i]] = i;
            URL_DEC[URL_ENC[i]] = i;
        }
    }

    private ColgramBase64() {}

    /** Standard RFC 4648 Base64 encoding with '=' padding. */
    public static String encodeToString(byte[] data) {
        return encode(data, STD_ENC, true);
    }

    /** RFC 4648 Base64URL encoding with '=' padding (e.g. Telethon StringSession). */
    public static String encodeUrl(byte[] data) {
        return encode(data, URL_ENC, true);
    }

    /** RFC 4648 Base64URL encoding without '=' padding. */
    public static String encodeUrlNoPad(byte[] data) {
        return encode(data, URL_ENC, false);
    }

    /** Standard RFC 4648 Base64 decoding (tolerates whitespace and optional padding). */
    public static byte[] decode(String text) {
        return decodeInternal(text, STD_DEC);
    }

    /** RFC 4648 Base64URL decoding (tolerates whitespace and optional padding). */
    public static byte[] decodeUrl(String text) {
        return decodeInternal(text, URL_DEC);
    }

    private static String encode(byte[] data, char[] table, boolean pad) {
        if (data == null || data.length == 0) {
            return "";
        }
        int len = data.length;
        int fullGroups = len / 3;
        int rem = len % 3;
        int outLen = fullGroups * 4 + (rem == 0 ? 0 : (pad ? 4 : rem + 1));
        char[] out = new char[outLen];
        int ip = 0;
        int op = 0;
        for (int g = 0; g < fullGroups; g++) {
            int b0 = data[ip++] & 0xFF;
            int b1 = data[ip++] & 0xFF;
            int b2 = data[ip++] & 0xFF;
            int triple = (b0 << 16) | (b1 << 8) | b2;
            out[op++] = table[(triple >>> 18) & 0x3F];
            out[op++] = table[(triple >>> 12) & 0x3F];
            out[op++] = table[(triple >>> 6) & 0x3F];
            out[op++] = table[triple & 0x3F];
        }
        if (rem == 1) {
            int b0 = data[ip] & 0xFF;
            out[op++] = table[(b0 >>> 2) & 0x3F];
            out[op++] = table[(b0 << 4) & 0x3F];
            if (pad) {
                out[op++] = '=';
                out[op] = '=';
            }
        } else if (rem == 2) {
            int b0 = data[ip++] & 0xFF;
            int b1 = data[ip] & 0xFF;
            int pair = (b0 << 8) | b1;
            out[op++] = table[(pair >>> 10) & 0x3F];
            out[op++] = table[(pair >>> 4) & 0x3F];
            out[op++] = table[(pair << 2) & 0x3F];
            if (pad) {
                out[op] = '=';
            }
        }
        return new String(out);
    }

    private static byte[] decodeInternal(String text, int[] table) {
        if (text == null) {
            throw new IllegalArgumentException("null base64 input");
        }
        int len = text.length();
        // Strip whitespace and collect valid symbols; reject invalid chars and misplaced padding.
        int[] vals = new int[len];
        int count = 0;
        boolean seenPad = false;
        int padCount = 0;
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') {
                continue;
            }
            if (ch == '=') {
                seenPad = true;
                padCount++;
                if (padCount > 2) {
                    throw new IllegalArgumentException("Invalid base64 padding");
                }
                continue;
            }
            if (seenPad) {
                throw new IllegalArgumentException("Illegal character after base64 padding");
            }
            if (ch >= 128) {
                throw new IllegalArgumentException("Illegal base64 character: " + ch);
            }
            int v = table[ch];
            if (v < 0) {
                throw new IllegalArgumentException("Illegal base64 character: " + ch);
            }
            vals[count++] = v;
        }
        if (count == 0) {
            if (padCount > 0) {
                throw new IllegalArgumentException("Invalid base64 input");
            }
            return new byte[0];
        }
        int rem = count & 3;
        if (rem == 1) {
            throw new IllegalArgumentException("Invalid base64 length");
        }
        if (padCount > 0 && ((count + padCount) & 3) != 0) {
            throw new IllegalArgumentException("Invalid base64 padding length");
        }
        int outLen = (count / 4) * 3 + (rem == 2 ? 1 : (rem == 3 ? 2 : 0));
        byte[] out = new byte[outLen];
        int ip = 0;
        int op = 0;
        int full = count - rem;
        while (ip < full) {
            int triple = (vals[ip++] << 18)
                    | (vals[ip++] << 12)
                    | (vals[ip++] << 6)
                    | vals[ip++];
            out[op++] = (byte) ((triple >>> 16) & 0xFF);
            out[op++] = (byte) ((triple >>> 8) & 0xFF);
            out[op++] = (byte) (triple & 0xFF);
        }
        if (rem == 2) {
            int bits = (vals[ip++] << 6) | vals[ip];
            out[op] = (byte) ((bits >>> 4) & 0xFF);
        } else if (rem == 3) {
            int bits = (vals[ip++] << 12) | (vals[ip++] << 6) | vals[ip];
            out[op++] = (byte) ((bits >>> 10) & 0xFF);
            out[op] = (byte) ((bits >>> 2) & 0xFF);
        }
        return out;
    }
}

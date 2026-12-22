package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java snapshot codec and AES-256-GCM encrypted envelope for {@link ColgramPersistentBackup}.
 * Intentionally free of any Android framework imports so it runs natively in host JVM tests.
 */
public final class ColgramBackupCodec {

    static final byte[] ENVELOPE_MAGIC = new byte[]{'C', 'G', 'B', '1'};
    static final byte[] STREAM_MAGIC = new byte[]{'C', 'G', 'B', '2'};
    static final byte FLAG_DEVICE_KEY = 0x00;
    static final byte FLAG_USER_PASSPHRASE = 0x01;
    static final byte FLAG_DEVICE_KEY_HKDF = 0x02;
    private static final byte[] HKDF_INFO_DEVICE_BACKUP =
            "colgram-backup-hkdf-v1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    static final int SALT_LEN = 16;
    static final int HEADER_LEN = ENVELOPE_MAGIC.length + 1 + SALT_LEN;
    static final int STREAM_NONCE_PREFIX_LEN = 8;
    static final int STREAM_HEADER_LEN = STREAM_MAGIC.length + 1 + SALT_LEN + STREAM_NONCE_PREFIX_LEN;

    static final int SNAPSHOT_MAGIC = 0x43474256; // "CGBV"
    static final int SNAPSHOT_VERSION = 1;
    static final int MAX_ENTRY_BYTES = 32 * 1024 * 1024;
    static final int MAX_TOTAL_BYTES = 96 * 1024 * 1024;
    static final int STREAM_BUFFER_BYTES = 65536;
    static final int STREAM_CHUNK_PLAIN_BYTES = 256 * 1024;

    private static final int CODEC_SLAB_BYTES = 65536;
    private static final int MAX_SNAPSHOT_GZIP_BYTES = MAX_TOTAL_BYTES + (4 * 1024 * 1024);
    private static final byte VAULT_BLOB_MAGIC = 0x43;
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_TAG_BYTES = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    private ColgramBackupCodec() {}

    public static boolean isAllowedRelativePath(String path) {
        if (path == null || path.isEmpty() || path.length() > 256) return false;
        if (path.startsWith("/") || path.startsWith("\\")) return false;
        if (path.indexOf('\0') >= 0 || path.contains("..") || path.contains("\\")) return false;
        return path.startsWith("shared_prefs/")
                || path.startsWith("files/")
                || path.startsWith("databases/")
                || path.startsWith("vault_raw/")
                || path.startsWith("account_export/");
    }

    private static boolean isPreCompressedEntryPath(String path) {
        if (path == null) return false;
        return path.endsWith(".gz") || path.contains(".gz.part");
    }

    /**
     * Fixed 64 KB slab buffer avoiding {@link ByteArrayOutputStream} exponential doubling copies
     * and giant transient LOS allocations when encoding large snapshots.
     */
    private static final class CodecSlabBuffer extends OutputStream {
        private final int slabSize;
        private final int maxBytes;
        private final ArrayList<byte[]> slabs = new ArrayList<>();
        private final byte[] singleByte = new byte[1];
        private int slabPos = 0;
        private int totalBytes = 0;

        CodecSlabBuffer(int slabSize, int maxBytes) {
            this.slabSize = slabSize;
            this.maxBytes = maxBytes;
        }

        @Override
        public void write(int b) {
            singleByte[0] = (byte) b;
            write(singleByte, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (b == null || len <= 0) return;
            if (len > maxBytes - totalBytes) {
                throw new IllegalStateException("Encoded snapshot exceeded size limit");
            }
            int remaining = len;
            int srcPos = off;
            while (remaining > 0) {
                if (slabs.isEmpty() || slabPos == slabSize) {
                    slabs.add(new byte[slabSize]);
                    slabPos = 0;
                }
                byte[] slab = slabs.get(slabs.size() - 1);
                int n = Math.min(remaining, slabSize - slabPos);
                System.arraycopy(b, srcPos, slab, slabPos, n);
                slabPos += n;
                srcPos += n;
                remaining -= n;
                totalBytes += n;
            }
        }

        byte[] toExactByteArray() {
            byte[] out = new byte[totalBytes];
            int dstPos = 0;
            int remaining = totalBytes;
            for (int i = 0; i < slabs.size() && remaining > 0; i++) {
                byte[] slab = slabs.get(i);
                int n = Math.min(remaining, slab.length);
                System.arraycopy(slab, 0, out, dstPos, n);
                dstPos += n;
                remaining -= n;
            }
            return out;
        }
    }

    public static void encodeSnapshotToStream(Map<String, byte[]> entries, long createdAtMs, OutputStream out)
            throws Exception {
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("Snapshot entries empty");
        }
        if (out == null) {
            throw new IllegalArgumentException("Snapshot output stream null");
        }
        int validCount = 0;
        boolean allPreCompressed = true;
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            if (isAllowedRelativePath(e.getKey()) && e.getValue() != null) {
                validCount++;
                if (!isPreCompressedEntryPath(e.getKey())) {
                    allPreCompressed = false;
                }
            }
        }
        final int compressionLevel = (validCount > 0 && allPreCompressed)
                ? Deflater.NO_COMPRESSION
                : Deflater.BEST_SPEED;
        try (GZIPOutputStream gz = new GZIPOutputStream(out, STREAM_BUFFER_BYTES) {
                 {
                     def.setLevel(compressionLevel);
                 }
             };
             DataOutputStream dos = new DataOutputStream(gz)) {
            dos.writeInt(SNAPSHOT_MAGIC);
            dos.writeInt(SNAPSHOT_VERSION);
            dos.writeLong(createdAtMs);
            dos.writeInt(validCount);
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                if (!isAllowedRelativePath(e.getKey()) || e.getValue() == null) continue;
                byte[] val = e.getValue();
                if (val.length > MAX_ENTRY_BYTES) {
                    throw new IllegalArgumentException("Entry too large: " + e.getKey());
                }
                dos.writeUTF(e.getKey());
                dos.writeInt(val.length);
                if (val.length > 0) dos.write(val);
            }
            dos.flush();
            gz.finish();
        }
    }

    public static byte[] encodeSnapshot(Map<String, byte[]> entries, long createdAtMs) throws Exception {
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("Snapshot entries empty");
        }
        CodecSlabBuffer rawOut = new CodecSlabBuffer(CODEC_SLAB_BYTES, MAX_SNAPSHOT_GZIP_BYTES);
        encodeSnapshotToStream(entries, createdAtMs, rawOut);
        return rawOut.toExactByteArray();
    }

    public static Map<String, byte[]> decodeSnapshot(byte[] gzipped) throws Exception {
        if (gzipped == null || gzipped.length < 4) {
            throw new IllegalArgumentException("Empty snapshot");
        }
        Map<String, byte[]> out = new LinkedHashMap<>();
        long totalBytes = 0L;
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(gzipped), STREAM_BUFFER_BYTES);
             DataInputStream dis = new DataInputStream(gz)) {
            int magic = dis.readInt();
            if (magic != SNAPSHOT_MAGIC) {
                throw new IllegalStateException("Invalid snapshot magic");
            }
            int version = dis.readInt();
            if (version != SNAPSHOT_VERSION) {
                throw new IllegalStateException("Unsupported snapshot version: " + version);
            }
            dis.readLong(); // createdAtMs
            int count = dis.readInt();
            if (count < 0 || count > 2048) {
                throw new IllegalStateException("Invalid entry count: " + count);
            }
            for (int i = 0; i < count; i++) {
                String path = dis.readUTF();
                int len = dis.readInt();
                if (!isAllowedRelativePath(path) || len < 0 || len > MAX_ENTRY_BYTES) {
                    throw new SecurityException("Rejected unsafe snapshot entry: " + path);
                }
                totalBytes += len;
                if (totalBytes > MAX_TOTAL_BYTES) {
                    throw new SecurityException("Snapshot exceeded size limit");
                }
                byte[] buf = new byte[len];
                if (len > 0) dis.readFully(buf);
                out.put(path, buf);
            }
        }
        return out;
    }

    public static boolean isPassphraseProtected(byte[] envelope) {
        if (envelope == null || envelope.length < HEADER_LEN) return false;
        for (int i = 0; i < ENVELOPE_MAGIC.length; i++) {
            if (envelope[i] != ENVELOPE_MAGIC[i]) return false;
        }
        return envelope[ENVELOPE_MAGIC.length] == FLAG_USER_PASSPHRASE;
    }

    /**
     * Single-pass RFC 5869 HKDF-SHA256 (extract + 1-block expand = 2 HMAC-SHA256 ops) for
     * already high-entropy 256-bit AndroidKeyStore device keys. Avoids burning 210,000 PBKDF2
     * iterations on every automatic snapshot while preserving domain separation and per-file salt.
     */
    static byte[] deriveDeviceKeyHkdf(char[] keyMaterial, byte[] salt) throws GeneralSecurityException {
        if (keyMaterial == null || keyMaterial.length == 0) {
            throw new GeneralSecurityException("Empty key material");
        }
        byte[] ikm = new byte[keyMaterial.length];
        byte[] prk = null;
        try {
            for (int i = 0; i < keyMaterial.length; i++) {
                ikm[i] = (byte) (keyMaterial[i] & 0xFF);
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            byte[] effectiveSalt = (salt != null && salt.length > 0) ? salt : new byte[32];
            mac.init(new SecretKeySpec(effectiveSalt, "HmacSHA256"));
            prk = mac.doFinal(ikm);

            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(HKDF_INFO_DEVICE_BACKUP);
            mac.update((byte) 0x01);
            return mac.doFinal();
        } finally {
            ColgramCryptoVault.zeroize(ikm);
            ColgramCryptoVault.zeroize(prk);
        }
    }

    private static byte[] deriveBackupKeyForFlags(byte flags, char[] keyMaterial, byte[] salt)
            throws GeneralSecurityException {
        if (flags == FLAG_DEVICE_KEY_HKDF) {
            return deriveDeviceKeyHkdf(keyMaterial, salt);
        }
        if (flags == FLAG_DEVICE_KEY || flags == FLAG_USER_PASSPHRASE) {
            return ColgramCryptoVault.deriveKey(keyMaterial, salt);
        }
        throw new GeneralSecurityException("Invalid backup flags: " + (flags & 0xFF));
    }

    public static byte[] encryptEnvelope(byte[] snapshotPlain, char[] keyMaterial, boolean userPassphrase)
            throws GeneralSecurityException {
        if (snapshotPlain == null || snapshotPlain.length == 0) {
            throw new GeneralSecurityException("Empty payload");
        }
        if (keyMaterial == null || keyMaterial.length == 0) {
            throw new GeneralSecurityException("Empty key material");
        }
        byte[] salt = ColgramCryptoVault.newSalt();
        byte flags = userPassphrase ? FLAG_USER_PASSPHRASE : FLAG_DEVICE_KEY_HKDF;
        byte[] header = new byte[HEADER_LEN];
        System.arraycopy(ENVELOPE_MAGIC, 0, header, 0, ENVELOPE_MAGIC.length);
        header[ENVELOPE_MAGIC.length] = flags;
        System.arraycopy(salt, 0, header, ENVELOPE_MAGIC.length + 1, SALT_LEN);

        byte[] key = deriveBackupKeyForFlags(flags, keyMaterial, salt);
        try {
            byte[] iv = new byte[GCM_IV_LEN];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            SecretKeySpec k = new SecretKeySpec(key, "AES");
            c.init(Cipher.ENCRYPT_MODE, k, new GCMParameterSpec(GCM_TAG_BITS, iv));
            c.updateAAD(header);
            int bodyOffset = HEADER_LEN + 1 + GCM_IV_LEN;
            int expectedCtLen = c.getOutputSize(snapshotPlain.length);
            byte[] out = new byte[bodyOffset + expectedCtLen];
            System.arraycopy(header, 0, out, 0, HEADER_LEN);
            out[HEADER_LEN] = VAULT_BLOB_MAGIC;
            System.arraycopy(iv, 0, out, HEADER_LEN + 1, GCM_IV_LEN);
            int written = c.doFinal(snapshotPlain, 0, snapshotPlain.length, out, bodyOffset);
            if (written != expectedCtLen) {
                return Arrays.copyOf(out, bodyOffset + written);
            }
            return out;
        } finally {
            ColgramCryptoVault.zeroize(key);
        }
    }

    public static byte[] decryptEnvelope(byte[] envelope, char[] keyMaterial)
            throws GeneralSecurityException {
        if (envelope == null || envelope.length <= HEADER_LEN + 1 + GCM_IV_LEN + GCM_TAG_BYTES) {
            throw new GeneralSecurityException("Truncated backup file");
        }
        for (int i = 0; i < ENVELOPE_MAGIC.length; i++) {
            if (envelope[i] != ENVELOPE_MAGIC[i]) {
                throw new GeneralSecurityException("Invalid Colgram backup header");
            }
        }
        if (keyMaterial == null || keyMaterial.length == 0) {
            throw new GeneralSecurityException("Missing decryption key");
        }
        if (envelope[HEADER_LEN] != VAULT_BLOB_MAGIC) {
            throw new GeneralSecurityException("bad vault blob");
        }
        byte flags = envelope[ENVELOPE_MAGIC.length];
        byte[] salt = Arrays.copyOfRange(envelope, ENVELOPE_MAGIC.length + 1, HEADER_LEN);
        byte[] key = deriveBackupKeyForFlags(flags, keyMaterial, salt);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            SecretKeySpec k = new SecretKeySpec(key, "AES");
            c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(GCM_TAG_BITS, envelope, HEADER_LEN + 1, GCM_IV_LEN));
            c.updateAAD(envelope, 0, HEADER_LEN);
            int ctOffset = HEADER_LEN + 1 + GCM_IV_LEN;
            return c.doFinal(envelope, ctOffset, envelope.length - ctOffset);
        } finally {
            ColgramCryptoVault.zeroize(key);
        }
    }

    // =========================================================================================
    // Streaming Chunked AES-256-GCM (CGB2) for Large App-Private Vault DB Backups (~640 KB RAM)
    // =========================================================================================

    public static boolean isStreamEnvelope(byte[] prefix) {
        if (prefix == null || prefix.length < STREAM_MAGIC.length) return false;
        for (int i = 0; i < STREAM_MAGIC.length; i++) {
            if (prefix[i] != STREAM_MAGIC[i]) return false;
        }
        return true;
    }

    private static void writeBeInt32(byte[] dst, int off, int value) {
        dst[off] = (byte) ((value >>> 24) & 0xFF);
        dst[off + 1] = (byte) ((value >>> 16) & 0xFF);
        dst[off + 2] = (byte) ((value >>> 8) & 0xFF);
        dst[off + 3] = (byte) (value & 0xFF);
    }

    private static int readBeInt32(byte[] src, int off) {
        return ((src[off] & 0xFF) << 24)
                | ((src[off + 1] & 0xFF) << 16)
                | ((src[off + 2] & 0xFF) << 8)
                | (src[off + 3] & 0xFF);
    }

    private static void readFullyOrThrow(InputStream in, byte[] buf, int off, int len) throws IOException {
        int pos = 0;
        while (pos < len) {
            int n = in.read(buf, off + pos, len - pos);
            if (n < 0) {
                throw new EOFException("Unexpected EOF in stream backup");
            }
            pos += n;
        }
    }

    private static final class ChunkedAeadOutputStream extends OutputStream {
        private final OutputStream out;
        private final SecretKeySpec secretKey;
        private final Cipher cipher;
        private final byte[] iv = new byte[GCM_IV_LEN];
        private final byte[] aad = new byte[STREAM_HEADER_LEN + 5];
        private final byte[] chunkHdr = new byte[5];
        private final byte[] plainBuf = new byte[STREAM_CHUNK_PLAIN_BYTES];
        private final byte[] ctBuf = new byte[STREAM_CHUNK_PLAIN_BYTES + GCM_TAG_BYTES];
        private final byte[] singleByte = new byte[1];
        private int plainPos = 0;
        private int chunkIndex = 0;
        private boolean finished = false;

        ChunkedAeadOutputStream(OutputStream out, byte[] key, byte[] header, byte[] noncePrefix)
                throws GeneralSecurityException {
            this.out = out;
            this.secretKey = new SecretKeySpec(key, "AES");
            this.cipher = Cipher.getInstance("AES/GCM/NoPadding");
            System.arraycopy(noncePrefix, 0, this.iv, 0, STREAM_NONCE_PREFIX_LEN);
            System.arraycopy(header, 0, this.aad, 0, STREAM_HEADER_LEN);
        }

        @Override
        public void write(int b) throws IOException {
            singleByte[0] = (byte) b;
            write(singleByte, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (finished) {
                throw new IOException("Stream already finished");
            }
            if (b == null || len <= 0) return;
            int srcPos = off;
            int remaining = len;
            while (remaining > 0) {
                if (plainPos == STREAM_CHUNK_PLAIN_BYTES) {
                    emitChunk(false);
                }
                int n = Math.min(remaining, STREAM_CHUNK_PLAIN_BYTES - plainPos);
                System.arraycopy(b, srcPos, plainBuf, plainPos, n);
                plainPos += n;
                srcPos += n;
                remaining -= n;
            }
        }

        void finish() throws IOException {
            if (finished) return;
            emitChunk(true);
            finished = true;
            out.flush();
        }

        void zeroizeBuffers() {
            Arrays.fill(plainBuf, (byte) 0);
            Arrays.fill(iv, (byte) 0);
            Arrays.fill(aad, (byte) 0);
        }

        private void emitChunk(boolean isFinal) throws IOException {
            if (chunkIndex < 0) {
                throw new IOException("Stream chunk index overflow");
            }
            byte flagByte = isFinal ? (byte) 1 : (byte) 0;
            writeBeInt32(iv, STREAM_NONCE_PREFIX_LEN, chunkIndex);
            writeBeInt32(aad, STREAM_HEADER_LEN, chunkIndex);
            aad[STREAM_HEADER_LEN + 4] = flagByte;
            try {
                cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
                cipher.updateAAD(aad);
                int ctLen = cipher.doFinal(plainBuf, 0, plainPos, ctBuf, 0);
                writeBeInt32(chunkHdr, 0, ctLen);
                chunkHdr[4] = flagByte;
                out.write(chunkHdr, 0, 5);
                out.write(ctBuf, 0, ctLen);
                plainPos = 0;
                chunkIndex++;
            } catch (GeneralSecurityException gse) {
                throw new IOException("Stream AEAD encrypt failed", gse);
            }
        }
    }

    private static final class ChunkedAeadInputStream extends InputStream {
        private final InputStream in;
        private final SecretKeySpec secretKey;
        private final Cipher cipher;
        private final byte[] iv = new byte[GCM_IV_LEN];
        private final byte[] aad = new byte[STREAM_HEADER_LEN + 5];
        private final byte[] chunkHdr = new byte[5];
        private final byte[] ctBuf = new byte[STREAM_CHUNK_PLAIN_BYTES + GCM_TAG_BYTES];
        private final byte[] plainBuf = new byte[STREAM_CHUNK_PLAIN_BYTES];
        private final byte[] singleByte = new byte[1];
        private int plainPos = 0;
        private int plainLimit = 0;
        private int chunkIndex = 0;
        private boolean finalChunkSeen = false;
        private GeneralSecurityException cryptoError = null;

        ChunkedAeadInputStream(InputStream in, byte[] key, byte[] header, byte[] noncePrefix)
                throws GeneralSecurityException {
            this.in = in;
            this.secretKey = new SecretKeySpec(key, "AES");
            this.cipher = Cipher.getInstance("AES/GCM/NoPadding");
            System.arraycopy(noncePrefix, 0, this.iv, 0, STREAM_NONCE_PREFIX_LEN);
            System.arraycopy(header, 0, this.aad, 0, STREAM_HEADER_LEN);
        }

        GeneralSecurityException getCryptoError() {
            return cryptoError;
        }

        @Override
        public int read() throws IOException {
            int n = read(singleByte, 0, 1);
            return n < 0 ? -1 : (singleByte[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len <= 0) return 0;
            if (plainPos >= plainLimit) {
                int refilled = refill();
                if (refilled < 0) return -1;
            }
            int avail = Math.min(len, plainLimit - plainPos);
            System.arraycopy(plainBuf, plainPos, b, off, avail);
            plainPos += avail;
            return avail;
        }

        void verifyComplete() throws GeneralSecurityException, IOException {
            if (cryptoError != null) {
                throw cryptoError;
            }
            while (!finalChunkSeen) {
                int r = refill();
                if (r > 0) {
                    GeneralSecurityException gse = new GeneralSecurityException("Unexpected data after stream payload");
                    cryptoError = gse;
                    throw gse;
                }
            }
            if (cryptoError != null) {
                throw cryptoError;
            }
        }

        void zeroizeBuffers() {
            Arrays.fill(plainBuf, (byte) 0);
            Arrays.fill(iv, (byte) 0);
            Arrays.fill(aad, (byte) 0);
        }

        private int refill() throws IOException {
            if (finalChunkSeen) return -1;
            if (chunkIndex < 0) {
                cryptoError = new GeneralSecurityException("Stream chunk index overflow");
                throw new IOException(cryptoError.getMessage(), cryptoError);
            }
            try {
                readFullyOrThrow(in, chunkHdr, 0, 5);
            } catch (EOFException eof) {
                cryptoError = new GeneralSecurityException("Truncated stream backup");
                throw new IOException(cryptoError.getMessage(), cryptoError);
            }
            int ctLen = readBeInt32(chunkHdr, 0);
            byte flagByte = chunkHdr[4];
            if (ctLen < GCM_TAG_BYTES
                    || ctLen > STREAM_CHUNK_PLAIN_BYTES + GCM_TAG_BYTES
                    || (flagByte != 0 && flagByte != 1)) {
                cryptoError = new GeneralSecurityException("Corrupt stream backup chunk header");
                throw new IOException(cryptoError.getMessage(), cryptoError);
            }
            try {
                readFullyOrThrow(in, ctBuf, 0, ctLen);
            } catch (EOFException eof) {
                cryptoError = new GeneralSecurityException("Truncated stream backup chunk");
                throw new IOException(cryptoError.getMessage(), cryptoError);
            }
            writeBeInt32(iv, STREAM_NONCE_PREFIX_LEN, chunkIndex);
            writeBeInt32(aad, STREAM_HEADER_LEN, chunkIndex);
            aad[STREAM_HEADER_LEN + 4] = flagByte;
            try {
                cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
                cipher.updateAAD(aad);
                int plainLen = cipher.doFinal(ctBuf, 0, ctLen, plainBuf, 0);
                chunkIndex++;
                if (flagByte == 1) {
                    if (in.read() != -1) {
                        cryptoError = new GeneralSecurityException("Trailing data after final stream chunk");
                        throw new IOException(cryptoError.getMessage(), cryptoError);
                    }
                    finalChunkSeen = true;
                    if (plainLen == 0) {
                        plainPos = 0;
                        plainLimit = 0;
                        return -1;
                    }
                } else if (plainLen == 0) {
                    cryptoError = new GeneralSecurityException("Empty non-final stream chunk");
                    throw new IOException(cryptoError.getMessage(), cryptoError);
                }
                plainPos = 0;
                plainLimit = plainLen;
                return plainLen;
            } catch (GeneralSecurityException gse) {
                cryptoError = gse;
                throw new IOException("Stream AEAD decrypt failed", gse);
            }
        }
    }

    /**
     * Single-pass streaming GZIP ({@link Deflater#BEST_SPEED}, 64 KB buffer) + chunked AES-256-GCM
     * ({@code CGB2}, 256 KB authenticated chunks) directly from {@code srcFile} to {@code out}.
     * Keeps peak Java heap under ~640 KB even for 128 MB SQLite databases (zero multi-MB LOS arrays).
     */
    public static void encryptGzipFileToStream(
            File srcFile, OutputStream out, char[] keyMaterial, boolean userPassphrase, long maxSourceBytes)
            throws Exception {
        if (srcFile == null || !srcFile.isFile()) {
            throw new IllegalArgumentException("Missing source file");
        }
        if (out == null) {
            throw new IllegalArgumentException("Missing output stream");
        }
        if (keyMaterial == null || keyMaterial.length == 0) {
            throw new GeneralSecurityException("Empty key material");
        }
        if (srcFile.length() > maxSourceBytes) {
            throw new IllegalStateException("Source file exceeds backup limit");
        }
        byte[] salt = ColgramCryptoVault.newSalt();
        byte[] noncePrefix = new byte[STREAM_NONCE_PREFIX_LEN];
        RANDOM.nextBytes(noncePrefix);
        byte flags = userPassphrase ? FLAG_USER_PASSPHRASE : FLAG_DEVICE_KEY_HKDF;
        byte[] header = new byte[STREAM_HEADER_LEN];
        System.arraycopy(STREAM_MAGIC, 0, header, 0, STREAM_MAGIC.length);
        header[STREAM_MAGIC.length] = flags;
        System.arraycopy(salt, 0, header, STREAM_MAGIC.length + 1, SALT_LEN);
        System.arraycopy(noncePrefix, 0, header, STREAM_MAGIC.length + 1 + SALT_LEN, STREAM_NONCE_PREFIX_LEN);

        byte[] key = deriveBackupKeyForFlags(flags, keyMaterial, salt);
        ChunkedAeadOutputStream aeadOut = null;
        try {
            out.write(header);
            aeadOut = new ChunkedAeadOutputStream(out, key, header, noncePrefix);
            byte[] readBuf = new byte[STREAM_BUFFER_BYTES];
            long totalRead = 0L;
            try (FileInputStream fis = new FileInputStream(srcFile);
                 GZIPOutputStream gz = new GZIPOutputStream(aeadOut, STREAM_BUFFER_BYTES) {
                     {
                         def.setLevel(Deflater.BEST_SPEED);
                     }
                 }) {
                int n;
                while ((n = fis.read(readBuf)) > 0) {
                    totalRead += n;
                    if (totalRead > maxSourceBytes) {
                        throw new IllegalStateException("Source file grew past backup limit");
                    }
                    gz.write(readBuf, 0, n);
                }
                gz.finish();
            }
            aeadOut.finish();
        } finally {
            ColgramCryptoVault.zeroize(key);
            if (aeadOut != null) {
                aeadOut.zeroizeBuffers();
            }
        }
    }

    /**
     * Streaming authenticated decrypt + GZIP inflate of a {@code CGB2} backup directly into {@code targetFile}.
     * Deletes {@code targetFile} and throws {@link GeneralSecurityException} / {@link SecurityException}
     * if authentication, truncation, trailing data, or {@code maxDecompressedBytes} fails.
     */
    public static long decryptGzipStreamToFile(
            InputStream in, File targetFile, char[] keyMaterial, long maxDecompressedBytes)
            throws Exception {
        if (in == null || targetFile == null) {
            throw new IllegalArgumentException("Missing stream or target file");
        }
        if (keyMaterial == null || keyMaterial.length == 0) {
            throw new GeneralSecurityException("Missing decryption key");
        }
        byte[] header = new byte[STREAM_HEADER_LEN];
        try {
            readFullyOrThrow(in, header, 0, STREAM_HEADER_LEN);
        } catch (EOFException eof) {
            throw new GeneralSecurityException("Truncated stream backup header");
        }
        if (!isStreamEnvelope(header)) {
            throw new GeneralSecurityException("Invalid Colgram stream backup header");
        }
        byte flags = header[STREAM_MAGIC.length];
        if (flags != FLAG_DEVICE_KEY && flags != FLAG_USER_PASSPHRASE && flags != FLAG_DEVICE_KEY_HKDF) {
            throw new GeneralSecurityException("Invalid stream backup flags");
        }
        byte[] salt = Arrays.copyOfRange(header, STREAM_MAGIC.length + 1, STREAM_MAGIC.length + 1 + SALT_LEN);
        byte[] noncePrefix = Arrays.copyOfRange(header, STREAM_MAGIC.length + 1 + SALT_LEN, STREAM_HEADER_LEN);
        byte[] key = deriveBackupKeyForFlags(flags, keyMaterial, salt);
        ChunkedAeadInputStream aeadIn = null;
        try {
            aeadIn = new ChunkedAeadInputStream(in, key, header, noncePrefix);
            long total = 0L;
            byte[] buf = new byte[STREAM_BUFFER_BYTES];
            try (GZIPInputStream gis = new GZIPInputStream(aeadIn, STREAM_BUFFER_BYTES);
                 FileOutputStream fos = new FileOutputStream(targetFile)) {
                int n;
                while ((n = gis.read(buf)) > 0) {
                    total += n;
                    if (total > maxDecompressedBytes) {
                        throw new SecurityException("Decompressed stream backup exceeded size limit");
                    }
                    fos.write(buf, 0, n);
                }
                aeadIn.verifyComplete();
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {}
            }
            return total;
        } catch (Throwable err) {
            //noinspection ResultOfMethodCallIgnored
            targetFile.delete();
            if (aeadIn != null && aeadIn.getCryptoError() != null) {
                throw aeadIn.getCryptoError();
            }
            throw err;
        } finally {
            ColgramCryptoVault.zeroize(key);
            if (aeadIn != null) {
                aeadIn.zeroizeBuffers();
            }
        }
    }

    // =========================================================================================
    // Portable Single-Account Encrypted Archive (.colgram-acc) & tgnet.dat / StringSession Codec
    // =========================================================================================

    public static final String ACCOUNT_EXPORT_META_PATH = "account_export/meta.properties";
    public static final String ACCOUNT_EXPORT_USERCONFIG_PATH = "account_export/userconfing.xml";
    public static final String ACCOUNT_EXPORT_TGNET_PREFIX = "account_export/tgnet/";
    public static final int MIN_EXPORT_PASSPHRASE_LEN = 4;

    private static final int TL_BOOL_TRUE = 0x997275b5;
    private static final int TL_BOOL_FALSE = 0xbc799737;

    public static final class SingleAccountArchive {
        public final long userId;
        public final String name;
        public final String username;
        public final String phone;
        public final boolean isBot;
        public final String botToken;
        public final int dcId;
        public final long exportedAtMs;
        public final byte[] userConfigXml;
        public final Map<String, byte[]> tgnetFiles;

        public SingleAccountArchive(
                long userId,
                String name,
                String username,
                String phone,
                boolean isBot,
                String botToken,
                int dcId,
                long exportedAtMs,
                byte[] userConfigXml,
                Map<String, byte[]> tgnetFiles) {
            this.userId = userId;
            this.name = name != null ? name : "";
            this.username = username != null ? username : "";
            this.phone = phone != null ? phone : "";
            this.isBot = isBot;
            this.botToken = botToken != null ? botToken : "";
            this.dcId = dcId;
            this.exportedAtMs = exportedAtMs;
            this.userConfigXml = userConfigXml != null ? userConfigXml : new byte[0];
            this.tgnetFiles = tgnetFiles != null ? tgnetFiles : new LinkedHashMap<>();
        }
    }

    public static final class TgnetSessionInfo {
        public final int dcId;
        public final boolean testBackend;
        public final String dcAddress;
        public final int dcPort;
        public final byte[] authKeyPerm;
        public final long authKeyPermId;

        public TgnetSessionInfo(
                int dcId,
                boolean testBackend,
                String dcAddress,
                int dcPort,
                byte[] authKeyPerm,
                long authKeyPermId) {
            this.dcId = dcId;
            this.testBackend = testBackend;
            this.dcAddress = dcAddress != null ? dcAddress : defaultDcIpv4(dcId);
            this.dcPort = dcPort > 0 ? dcPort : 443;
            this.authKeyPerm = authKeyPerm;
            this.authKeyPermId = authKeyPermId;
        }
    }

    public static String defaultDcIpv4(int dcId) {
        switch (dcId) {
            case 1: return "149.154.175.53";
            case 2: return "149.154.167.51";
            case 3: return "149.154.175.100";
            case 4: return "149.154.167.91";
            case 5: return "91.108.56.130";
            default: return "149.154.167.51";
        }
    }

    public static byte[] encodeSingleAccountArchive(
            long userId,
            String name,
            String username,
            String phone,
            boolean isBot,
            String botToken,
            int dcId,
            byte[] userConfigXml,
            Map<String, byte[]> tgnetFiles,
            char[] passphrase) throws Exception {
        if (passphrase == null || passphrase.length < MIN_EXPORT_PASSPHRASE_LEN) {
            throw new GeneralSecurityException("Passphrase must be at least " + MIN_EXPORT_PASSPHRASE_LEN + " characters");
        }
        boolean hasXml = userConfigXml != null && userConfigXml.length > 0;
        boolean hasDat = tgnetFiles != null && !tgnetFiles.isEmpty();
        if (!hasXml && !hasDat) {
            throw new IllegalArgumentException("Account session has neither userconfing nor tgnet.dat");
        }
        int effectiveDc = dcId;
        if (effectiveDc <= 0 && tgnetFiles != null) {
            byte[] mainDat = tgnetFiles.get("tgnet.dat");
            TgnetSessionInfo parsed = parseTgnetDat(mainDat);
            if (parsed != null && parsed.dcId > 0) {
                effectiveDc = parsed.dcId;
            }
        }
        long nowMs = System.currentTimeMillis();
        java.util.Properties props = new java.util.Properties();
        props.setProperty("format", "colgram-single-account-v1");
        props.setProperty("userId", Long.toString(userId));
        props.setProperty("name", name != null ? name : "");
        props.setProperty("username", username != null ? username : "");
        props.setProperty("phone", phone != null ? phone : "");
        props.setProperty("isBot", Boolean.toString(isBot));
        props.setProperty("botToken", botToken != null ? botToken : "");
        props.setProperty("dcId", Integer.toString(effectiveDc));
        props.setProperty("exportedAtMs", Long.toString(nowMs));

        ByteArrayOutputStream metaOut = new ByteArrayOutputStream(512);
        props.store(metaOut, null);

        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put(ACCOUNT_EXPORT_META_PATH, metaOut.toByteArray());
        if (hasXml) {
            entries.put(ACCOUNT_EXPORT_USERCONFIG_PATH, userConfigXml);
        }
        if (tgnetFiles != null) {
            for (Map.Entry<String, byte[]> e : tgnetFiles.entrySet()) {
                String k = e.getKey();
                byte[] v = e.getValue();
                if (k == null || v == null) continue;
                String cleanName = sanitizeSimpleFileName(k);
                if (!cleanName.isEmpty()) {
                    entries.put(ACCOUNT_EXPORT_TGNET_PREFIX + cleanName, v);
                }
            }
        }
        byte[] snapshot = encodeSnapshot(entries, nowMs);
        try {
            return encryptEnvelope(snapshot, passphrase, true);
        } finally {
            ColgramCryptoVault.zeroize(snapshot);
        }
    }

    public static SingleAccountArchive decodeSingleAccountArchive(byte[] envelope, char[] passphrase) throws Exception {
        if (!isPassphraseProtected(envelope)) {
            throw new GeneralSecurityException("Not a passphrase-protected .colgram-acc archive");
        }
        if (passphrase == null || passphrase.length == 0) {
            throw new GeneralSecurityException("Passphrase required");
        }
        byte[] plainSnap = decryptEnvelope(envelope, passphrase);
        try {
            Map<String, byte[]> entries = decodeSnapshot(plainSnap);
            byte[] metaBytes = entries.get(ACCOUNT_EXPORT_META_PATH);
            if (metaBytes == null || metaBytes.length == 0) {
                throw new IllegalArgumentException("Archive is not a single-account .colgram-acc export");
            }
            java.util.Properties props = new java.util.Properties();
            props.load(new ByteArrayInputStream(metaBytes));
            if (!"colgram-single-account-v1".equals(props.getProperty("format", ""))) {
                throw new IllegalArgumentException("Unsupported account archive format");
            }
            long userId = parseLongSafe(props.getProperty("userId"), 0L);
            String name = props.getProperty("name", "");
            String username = props.getProperty("username", "");
            String phone = props.getProperty("phone", "");
            boolean isBot = Boolean.parseBoolean(props.getProperty("isBot", "false"));
            String botToken = props.getProperty("botToken", "");
            int dcId = (int) parseLongSafe(props.getProperty("dcId"), 0L);
            long exportedAtMs = parseLongSafe(props.getProperty("exportedAtMs"), 0L);

            byte[] xml = entries.get(ACCOUNT_EXPORT_USERCONFIG_PATH);
            Map<String, byte[]> tgnet = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                String k = e.getKey();
                if (k != null && k.startsWith(ACCOUNT_EXPORT_TGNET_PREFIX)) {
                    String fname = sanitizeSimpleFileName(k.substring(ACCOUNT_EXPORT_TGNET_PREFIX.length()));
                    if (!fname.isEmpty() && e.getValue() != null) {
                        tgnet.put(fname, e.getValue());
                    }
                }
            }
            if ((xml == null || xml.length == 0) && tgnet.isEmpty()) {
                throw new IllegalArgumentException("Archive contains no session data");
            }
            return new SingleAccountArchive(
                    userId, name, username, phone, isBot, botToken, dcId, exportedAtMs, xml, tgnet);
        } finally {
            ColgramCryptoVault.zeroize(plainSnap);
        }
    }

    private static String sanitizeSimpleFileName(String name) {
        if (name == null) return "";
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        String base = slash >= 0 ? name.substring(slash + 1) : name;
        base = base.trim();
        if (base.isEmpty() || base.contains("..") || base.length() > 96) {
            return "";
        }
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok) return "";
        }
        return base;
    }

    private static long parseLongSafe(String raw, long def) {
        if (raw == null || raw.trim().isEmpty()) return def;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * Parses native {@code tgnet.dat} (ConnectionsManager v1..v5 + Datacenter v1..v13)
     * in pure Java and extracts the active DC's 256-byte permanent MTProto auth key.
     */
    public static TgnetSessionInfo parseTgnetDat(byte[] tgnetBytes) {
        if (tgnetBytes == null || tgnetBytes.length < 32) {
            return null;
        }
        try {
            LeReader r = new LeReader(tgnetBytes);
            int declaredSize = r.readInt32();
            int limit = (declaredSize > 0 && declaredSize + 4 <= tgnetBytes.length)
                    ? (declaredSize + 4)
                    : tgnetBytes.length;
            r.setLimit(limit);

            int version = r.readInt32();
            if (version < 1 || version > 5) {
                return null;
            }
            boolean testBackend = r.readBool();
            if (version >= 3) {
                r.readBool(); // clientBlocked
            }
            if (version >= 4) {
                r.readString(); // lastInitSystemLangcode
            }
            boolean hasCurrentDc = r.readBool();
            if (!hasCurrentDc) {
                return null;
            }
            int currentDcId = r.readInt32();
            r.readInt32(); // timeDifference
            r.readInt32(); // lastDcUpdateTime
            r.readInt64(); // pushSessionId
            if (version >= 2) {
                r.readBool(); // registeredForInternalPush
            }
            if (version >= 5) {
                r.readInt32(); // lastServerTime
            }
            int destroyCount = r.readInt32();
            if (destroyCount < 0 || destroyCount > 4096) {
                return null;
            }
            for (int i = 0; i < destroyCount; i++) {
                r.readInt64();
            }
            int dcCount = r.readInt32();
            if (dcCount <= 0 || dcCount > 64) {
                return null;
            }

            TgnetSessionInfo bestMatch = null;
            TgnetSessionInfo fallbackAuthorized = null;
            for (int d = 0; d < dcCount; d++) {
                int dcVer = r.readInt32();
                if (dcVer < 1 || dcVer > 20) {
                    return bestMatch != null ? bestMatch : fallbackAuthorized;
                }
                int dcId = r.readInt32();
                if (dcVer >= 3) {
                    r.readInt32(); // lastInitVersion
                }
                if (dcVer >= 10) {
                    r.readInt32(); // lastInitMediaVersion
                }
                int addrLists = dcVer >= 5 ? 4 : 1;
                String firstIpv4 = null;
                int firstPort = 443;
                for (int b = 0; b < addrLists; b++) {
                    int addrCount = r.readInt32();
                    if (addrCount < 0 || addrCount > 512) {
                        return bestMatch != null ? bestMatch : fallbackAuthorized;
                    }
                    for (int a = 0; a < addrCount; a++) {
                        String ip = r.readString();
                        int port = r.readInt32();
                        int flags = dcVer >= 7 ? r.readInt32() : 0;
                        String secret = dcVer >= 9 ? r.readString() : "";
                        if (b == 0 && firstIpv4 == null && ip != null && !ip.isEmpty() && (flags == 0 || secret.isEmpty())) {
                            firstIpv4 = ip;
                            firstPort = port;
                        }
                    }
                }
                boolean isCdn = dcVer >= 6 && r.readBool();
                int permLen = r.readInt32();
                byte[] permKey = permLen > 0 ? r.readRawBytes(permLen) : null;
                long permKeyId = 0L;
                if (dcVer >= 4) {
                    permKeyId = r.readInt64();
                } else {
                    int idLen = r.readInt32();
                    if (idLen != 0) permKeyId = r.readInt64();
                }
                if (dcVer >= 8) {
                    int tempLen = r.readInt32();
                    if (tempLen > 0) r.readRawBytes(tempLen);
                    r.readInt64();
                }
                if (dcVer >= 12) {
                    int mediaTempLen = r.readInt32();
                    if (mediaTempLen > 0) r.readRawBytes(mediaTempLen);
                    r.readInt64();
                }
                int authorized = r.readInt32();
                int saltCount = r.readInt32();
                if (saltCount < 0 || saltCount > 2048) {
                    return bestMatch != null ? bestMatch : fallbackAuthorized;
                }
                for (int s = 0; s < saltCount; s++) {
                    r.readInt32();
                    r.readInt32();
                    r.readInt64();
                }
                if (dcVer >= 13) {
                    int mediaSaltCount = r.readInt32();
                    if (mediaSaltCount < 0 || mediaSaltCount > 2048) {
                        return bestMatch != null ? bestMatch : fallbackAuthorized;
                    }
                    for (int s = 0; s < mediaSaltCount; s++) {
                        r.readInt32();
                        r.readInt32();
                        r.readInt64();
                    }
                }

                if (!isCdn && permKey != null && permKey.length == 256) {
                    TgnetSessionInfo info = new TgnetSessionInfo(
                            dcId, testBackend, firstIpv4 != null ? firstIpv4 : defaultDcIpv4(dcId),
                            firstPort, permKey, permKeyId);
                    if (dcId == currentDcId) {
                        bestMatch = info;
                    } else if (fallbackAuthorized == null && authorized != 0) {
                        fallbackAuthorized = info;
                    }
                }
            }
            return bestMatch != null ? bestMatch : fallbackAuthorized;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Encodes a {@link TgnetSessionInfo} into a standard Telethon v1 StringSession
     * ({@code '1' + Base64UrlSafe(dcId[1] + ip[4] + port[2 BE] + authKey[256])}).
     */
    public static String toTelethonStringSession(TgnetSessionInfo info) {
        if (info == null || info.authKeyPerm == null || info.authKeyPerm.length != 256) {
            return null;
        }
        if (info.dcId < 1 || info.dcId > 255) {
            return null;
        }
        byte[] ipBytes = parseIpv4Literal(info.dcAddress);
        if (ipBytes == null) {
            ipBytes = parseIpv4Literal(defaultDcIpv4(info.dcId));
        }
        if (ipBytes == null) {
            return null;
        }
        int port = (info.dcPort > 0 && info.dcPort <= 65535) ? info.dcPort : 443;
        byte[] raw = new byte[1 + 4 + 2 + 256];
        raw[0] = (byte) (info.dcId & 0xFF);
        System.arraycopy(ipBytes, 0, raw, 1, 4);
        raw[5] = (byte) ((port >>> 8) & 0xFF);
        raw[6] = (byte) (port & 0xFF);
        System.arraycopy(info.authKeyPerm, 0, raw, 7, 256);
        try {
            return "1" + ColgramBase64.encodeUrl(raw);
        } finally {
            ColgramCryptoVault.zeroize(raw);
        }
    }

    /**
     * Parses a Telethon v1 StringSession (IPv4 263B or IPv6 275B payload) into {@link TgnetSessionInfo}.
     */
    public static TgnetSessionInfo parseTelethonStringSession(String sessionStr) {
        if (sessionStr == null) return null;
        String clean = sessionStr.trim();
        if (clean.length() < 340 || clean.charAt(0) != '1') {
            return null;
        }
        String b64 = clean.substring(1).replace('-', '+').replace('_', '/');
        while ((b64.length() & 3) != 0) {
            b64 += "=";
        }
        byte[] raw;
        try {
            raw = ColgramBase64.decode(b64);
        } catch (IllegalArgumentException e) {
            return null;
        }
        try {
            int dcId;
            String ipStr;
            int port;
            int keyOffset;
            if (raw.length == 263) {
                dcId = raw[0] & 0xFF;
                ipStr = (raw[1] & 0xFF) + "." + (raw[2] & 0xFF) + "." + (raw[3] & 0xFF) + "." + (raw[4] & 0xFF);
                port = ((raw[5] & 0xFF) << 8) | (raw[6] & 0xFF);
                keyOffset = 7;
            } else if (raw.length == 275) {
                dcId = raw[0] & 0xFF;
                ipStr = defaultDcIpv4(dcId);
                port = ((raw[17] & 0xFF) << 8) | (raw[18] & 0xFF);
                keyOffset = 19;
            } else {
                return null;
            }
            if (dcId < 1 || dcId > 5) {
                return null;
            }
            byte[] authKey = Arrays.copyOfRange(raw, keyOffset, keyOffset + 256);
            long keyId = computeAuthKeyIdLe(authKey);
            return new TgnetSessionInfo(dcId, false, ipStr, port > 0 ? port : 443, authKey, keyId);
        } finally {
            ColgramCryptoVault.zeroize(raw);
        }
    }

    /**
     * Synthesizes a native {@code tgnet.dat} (ConnectionsManager v5 + Datacenter v13) from a
     * 256-byte MTProto permanent auth key so an imported session loads cleanly in {@code libtmessages}.
     */
    public static byte[] buildTgnetDat(TgnetSessionInfo info) throws Exception {
        if (info == null || info.authKeyPerm == null || info.authKeyPerm.length != 256) {
            throw new IllegalArgumentException("256-byte permanent auth key required");
        }
        long keyId = info.authKeyPermId != 0L ? info.authKeyPermId : computeAuthKeyIdLe(info.authKeyPerm);
        int nowSec = (int) (System.currentTimeMillis() / 1000L);
        long pushSessionId = 0x434F4C4752414D01L ^ System.nanoTime();
        if (pushSessionId == 0L) pushSessionId = 1L;

        LeWriter body = new LeWriter(1024);
        body.writeInt32(5); // ConnectionsManager configVersion = 5
        body.writeBool(info.testBackend);
        body.writeBool(false); // clientBlocked
        body.writeString("ru"); // lastInitSystemLangcode
        body.writeBool(true); // hasCurrentDc
        body.writeInt32(info.dcId);
        body.writeInt32(0); // timeDifference
        body.writeInt32(nowSec); // lastDcUpdateTime
        body.writeInt64(pushSessionId);
        body.writeBool(false); // registeredForInternalPush
        body.writeInt32(nowSec); // lastServerTime
        body.writeInt32(0); // sessionsToDestroy count
        body.writeInt32(1); // datacenters count

        // Datacenter v13
        body.writeInt32(13); // dc configVersion
        body.writeInt32(info.dcId);
        body.writeInt32(1); // lastInitVersion
        body.writeInt32(1); // lastInitMediaVersion
        // addressesIpv4
        body.writeInt32(1);
        body.writeString(info.dcAddress != null && !info.dcAddress.isEmpty() ? info.dcAddress : defaultDcIpv4(info.dcId));
        body.writeInt32(info.dcPort > 0 ? info.dcPort : 443);
        body.writeInt32(0); // flags
        body.writeString(""); // secret
        // addressesIpv6, addressesIpv4Download, addressesIpv6Download
        body.writeInt32(0);
        body.writeInt32(0);
        body.writeInt32(0);
        body.writeBool(false); // isCdnDatacenter
        body.writeInt32(256);
        body.writeRawBytes(info.authKeyPerm);
        body.writeInt64(keyId);
        body.writeInt32(0); // authKeyTemp len
        body.writeInt64(0L); // authKeyTempId
        body.writeInt32(0); // authKeyMediaTemp len
        body.writeInt64(0L); // authKeyMediaTempId
        body.writeInt32(1); // authorized = 1
        body.writeInt32(0); // serverSalts count
        body.writeInt32(0); // mediaServerSalts count

        byte[] payload = body.toByteArray();
        LeWriter framed = new LeWriter(4 + payload.length);
        framed.writeInt32(payload.length);
        framed.writeRawBytes(payload);
        return framed.toByteArray();
    }

    public static long computeAuthKeyIdLe(byte[] authKey256) {
        if (authKey256 == null || authKey256.length == 0) {
            return 0L;
        }
        try {
            java.security.MessageDigest sha1 = java.security.MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest(authKey256);
            long id = 0L;
            for (int i = 0; i < 8; i++) {
                id |= ((long) (digest[12 + i] & 0xFF)) << (8 * i);
            }
            return id;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    private static byte[] parseIpv4Literal(String ip) {
        if (ip == null) return null;
        String[] parts = ip.trim().split("\\.");
        if (parts.length != 4) return null;
        byte[] out = new byte[4];
        try {
            for (int i = 0; i < 4; i++) {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) return null;
                out[i] = (byte) v;
            }
            return out;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Synthesizes a minimal {@code userconfing.xml} carrying a serialized {@code TLRPC.TL_user}
     * so a raw {@code tgnet.dat} or Telethon StringSession activates a native account slot cleanly
     * (with {@code syncContacts=false} by default).
     */
    public static byte[] buildMinimalUserConfigXml(
            long userId, String firstName, String username, String phone, boolean isBot, int slot) {
        long safeUid = userId > 0L ? userId : 1L;
        LeWriter tlUser = new LeWriter(128);
        // TL_user_layer199 / minimal TL_userSelf legacy-safe constructor: 0x215c4438 or minimal flags:
        // Use upstream TL_user#20b1422 (layer 185+) or write base64 only when userId > 0:
        // Actually UserConfig.loadConfig() deserializes Base64 "user" via SerializedData -> TLRPC.User.TLdeserialize!
        // TL_userEmpty = 0xd3bc4b7a (id:long) is universally supported across ALL Telegram layers and immediately
        // gets replaced by MessagesController.loadCurrentUser() on connection! Even better: TL_userSelf_old2 or TL_userEmpty?
        // Wait: UserObject.isEmpty(TL_userEmpty) is true, whereas TL_userContact_old2 = 0xca3286d5:
        // id:int32! In 64-bit user IDs, let's check: TL_user_layer166 = 0xeb602f25: flags, flags2, id(long), access_hash(opt), first_name(opt)...
        int flags = 0;
        String fn = (firstName == null || firstName.trim().isEmpty()) ? ("UID " + safeUid) : firstName.trim();
        String un = username == null ? "" : username.trim();
        String ph = phone == null ? "" : phone.trim();
        flags |= 2; // first_name
        if (!un.isEmpty()) flags |= 8;
        if (!ph.isEmpty()) flags |= 16;
        flags |= 1024; // self
        if (isBot) flags |= 16384;

        tlUser.writeInt32(0xeb602f25); // TLRPC.TL_user_layer166 (64-bit id, stable in TLRPC.User.TLdeserialize)
        tlUser.writeInt32(flags);
        tlUser.writeInt32(0); // flags2
        tlUser.writeInt64(safeUid);
        tlUser.writeString(fn);
        if (!un.isEmpty()) tlUser.writeString(un);
        if (!ph.isEmpty()) tlUser.writeString(ph);
        if (isBot) tlUser.writeInt32(0); // bot_info_version

        String userB64 = ColgramBase64.encodeToString(tlUser.toByteArray());
        int loginTimeSec = (int) (System.currentTimeMillis() / 1000L);
        StringBuilder xml = new StringBuilder(512);
        xml.append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n");
        if (slot == 0) {
            xml.append("    <int name=\"selectedAccount\" value=\"0\" />\n");
        }
        xml.append("    <boolean name=\"registeredForPush\" value=\"false\" />\n");
        xml.append("    <boolean name=\"syncContacts\" value=\"false\" />\n");
        xml.append("    <boolean name=\"suggestContacts\" value=\"true\" />\n");
        xml.append("    <boolean name=\"contactsReimported\" value=\"true\" />\n");
        xml.append("    <int name=\"loginTime\" value=\"").append(loginTimeSec).append("\" />\n");
        xml.append("    <string name=\"user\">").append(userB64).append("</string>\n");
        xml.append("</map>\n");
        return xml.toString().getBytes( java.nio.charset.StandardCharsets.UTF_8);
    }

    private static final class LeReader {
        private final byte[] buf;
        private int pos;
        private int limit;

        LeReader(byte[] buf) {
            this.buf = buf;
            this.pos = 0;
            this.limit = buf.length;
        }

        void setLimit(int lim) {
            this.limit = Math.min(buf.length, Math.max(0, lim));
        }

        private void require(int n) {
            if (n < 0 || pos + n > limit) {
                throw new IllegalStateException("EOF in tgnet stream");
            }
        }

        int readInt32() {
            require(4);
            int v = (buf[pos] & 0xFF)
                    | ((buf[pos + 1] & 0xFF) << 8)
                    | ((buf[pos + 2] & 0xFF) << 16)
                    | ((buf[pos + 3] & 0xFF) << 24);
            pos += 4;
            return v;
        }

        long readInt64() {
            long lo = readInt32() & 0xFFFFFFFFL;
            long hi = readInt32() & 0xFFFFFFFFL;
            return lo | (hi << 32);
        }

        boolean readBool() {
            int v = readInt32();
            if (v == TL_BOOL_TRUE) return true;
            if (v == TL_BOOL_FALSE) return false;
            return v != 0;
        }

        byte[] readRawBytes(int len) {
            if (len < 0 || len > 1024 * 1024) {
                throw new IllegalStateException("Invalid raw len: " + len);
            }
            require(len);
            byte[] out = Arrays.copyOfRange(buf, pos, pos + len);
            pos += len;
            return out;
        }

        String readString() {
            require(1);
            int sl = 1;
            int l = buf[pos++] & 0xFF;
            if (l >= 254) {
                require(3);
                l = (buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8) | ((buf[pos + 2] & 0xFF) << 16);
                pos += 3;
                sl = 4;
            }
            if (l < 0 || l > 65536) {
                throw new IllegalStateException("Invalid TL string len: " + l);
            }
            require(l);
            String s = new String(buf, pos, l, java.nio.charset.StandardCharsets.UTF_8);
            pos += l;
            int pad = (4 - ((l + sl) & 3)) & 3;
            require(pad);
            pos += pad;
            return s;
        }
    }

    private static final class LeWriter {
        private final ByteArrayOutputStream out;

        LeWriter(int cap) {
            this.out = new ByteArrayOutputStream(cap);
        }

        void writeInt32(int v) {
            out.write(v & 0xFF);
            out.write((v >>> 8) & 0xFF);
            out.write((v >>> 16) & 0xFF);
            out.write((v >>> 24) & 0xFF);
        }

        void writeInt64(long v) {
            writeInt32((int) v);
            writeInt32((int) (v >>> 32));
        }

        void writeBool(boolean b) {
            writeInt32(b ? TL_BOOL_TRUE : TL_BOOL_FALSE);
        }

        void writeRawBytes(byte[] b) {
            if (b != null && b.length > 0) {
                out.write(b, 0, b.length);
            }
        }

        void writeString(String s) {
            byte[] bytes = (s != null ? s : "").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            int l = bytes.length;
            int sl;
            if (l <= 253) {
                out.write(l);
                sl = 1;
            } else {
                out.write(254);
                out.write(l & 0xFF);
                out.write((l >>> 8) & 0xFF);
                out.write((l >>> 16) & 0xFF);
                sl = 4;
            }
            if (l > 0) {
                out.write(bytes, 0, l);
            }
            int pad = (4 - ((l + sl) & 3)) & 3;
            for (int i = 0; i < pad; i++) {
                out.write(0);
            }
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }
    }
}

package org.colgram.core;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Persistent long-term structured user memory for Koliti AI ({@code koliti_user_memory_v1.json.gz}).
 * Stores up to 64 compact facts across categories ({@code profile}, {@code preference},
 * {@code project}, {@code contact}, {@code fact}) with BM25 + recency retrieval and automatic
 * RU/EN explicit cue extraction. Pure Java serialization (zero org.json dependency).
 */
public final class ColgramAiMemoryStore {

    public static final String FILE_NAME = "koliti_user_memory_v1.json.gz";
    public static final int MAX_FACTS = 64;
    private static final int MAX_FACT_LEN = 240;

    public static final class MemoryFact {
        public final String category;
        public final String text;
        public final long timestampMs;

        public MemoryFact(String category, String text, long timestampMs) {
            this.category = normalizeCategory(category);
            this.text = text == null ? "" : text.trim();
            this.timestampMs = timestampMs;
        }
    }

    private static final Object LOCK = new Object();
    private static final List<MemoryFact> FACTS = new ArrayList<>();
    private static final java.util.concurrent.ExecutorService IO_EXEC = createIoExecutor();
    private static File storeFile;
    private static boolean loaded;

    private static java.util.concurrent.ExecutorService createIoExecutor() {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                1,
                1,
                30L,
                java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "koliti-memory-store-io");
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 1);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static final Pattern TOKEN_PAT = Pattern.compile("[\\p{L}\\p{Nd}_]+");
    private static final Pattern RU_NAME = Pattern.compile(
            "(?iu)(?:^|[,.;!?\\s])меня\\s+зовут\\s+([\\p{L}][\\p{L}\\-]{1,30}(?:\\s+[\\p{L}][\\p{L}\\-]{1,30})?)");
    private static final Pattern EN_NAME = Pattern.compile(
            "(?iu)(?:^|[,.;!?\\s])my\\s+name\\s+is\\s+([A-Za-z][A-Za-z\\-]{1,30}(?:\\s+[A-Za-z][A-Za-z\\-]{1,30})?)");
    private static final Pattern RU_REMEMBER = Pattern.compile(
            "(?iu)(?:^|[,.;!?\\s])(?:запомни|не\\s+забудь)(?:\\s*,?\\s*что|\\s*[:\\-])?\\s+([^\\n!?]{4,220})");
    private static final Pattern EN_REMEMBER = Pattern.compile(
            "(?iu)(?:^|[,.;!?\\s])remember(?:\\s*,?\\s*that|\\s*[:\\-])?\\s+([^\\n!?]{4,220})");
    private static final Set<String> INVALID_NAME_WORDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "как", "что", "не", "li", "на", "в", "во", "к", "ко", "по", "о", "об", "обо",
            "из", "от", "до", "для", "с", "со", "у", "за", "про", "при", "под", "над",
            "и", "а", "но", "или", "да", "нет", "же", "ли", "бы", "это", "тут", "там",
            "меня", "тебя", "его", "ее", "её", "их", "мы", "вы", "он", "она", "они",
            "все", "всё", "никто", "ничего", "привет", "пока", "друзья", "коллеги",
            "брат", "друг", "подруга", "сегодня", "завтра", "сейчас", "зовут", "user", "the", "a", "an"
    ));

    private ColgramAiMemoryStore() {}

    public static void initAsync(Context ctx) {
        if (ctx == null) return;
        final File dir;
        try {
            Context app = ctx.getApplicationContext();
            dir = (app != null ? app : ctx).getFilesDir();
        } catch (Throwable ignored) {
            return;
        }
        initAsync(dir);
    }

    public static void initAsync(final File dir) {
        if (dir == null) return;
        IO_EXEC.execute(() -> {
            try {
                init(dir);
            } catch (Throwable ignored) {}
        });
    }

    public static void init(File dir) {
        if (dir == null) return;
        flushPendingWrites();
        synchronized (LOCK) {
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            File target = new File(dir, FILE_NAME);
            if (loaded && storeFile != null && storeFile.equals(target)) {
                return;
            }
            storeFile = target;
            loadLocked();
            loaded = true;
        }
    }

    private static void ensureLoaded(Context ctx) {
        synchronized (LOCK) {
            if (loaded && storeFile != null) {
                return;
            }
            if (ctx != null) {
                Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
                File dir = app.getFilesDir();
                if (dir != null) {
                    init(dir);
                    return;
                }
            }
            loaded = true;
        }
    }

    /** Clears in-memory state and file binding for isolated JVM unit tests. */
    public static void resetForTest() {
        synchronized (LOCK) {
            FACTS.clear();
            storeFile = null;
            loaded = false;
        }
    }

    public static String normalizeCategory(String raw) {
        if (raw == null) return "fact";
        String l = raw.trim().toLowerCase(Locale.ROOT);
        switch (l) {
            case "profile":
            case "preference":
            case "project":
            case "contact":
            case "fact":
                return l;
            default:
                return "fact";
        }
    }

    public static boolean rememberFact(Context ctx, String fact, String category) {
        ensureLoaded(ctx);
        String clean = sanitizeFact(fact);
        if (clean.length() < 3) return false;
        String cat = (category == null || category.trim().isEmpty())
                ? inferCategory(clean)
                : normalizeCategory(category);
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            String norm = normalizeText(clean);
            // Replace previous user name profile entry cleanly instead of stacking stale names.
            boolean isRuName = clean.toLowerCase(Locale.ROOT).startsWith("имя пользователя:");
            boolean isEnName = clean.toLowerCase(Locale.ROOT).startsWith("user name:");
            for (int i = FACTS.size() - 1; i >= 0; i--) {
                MemoryFact existing = FACTS.get(i);
                String exNorm = normalizeText(existing.text);
                String exLow = existing.text.toLowerCase(Locale.ROOT);
                if (exNorm.equals(norm)
                        || (isRuName && (exLow.startsWith("имя пользователя:") || exLow.startsWith("user name:")))
                        || (isEnName && (exLow.startsWith("user name:") || exLow.startsWith("имя пользователя:")))) {
                    FACTS.remove(i);
                }
            }
            FACTS.add(new MemoryFact(cat, clean, now));
            while (FACTS.size() > MAX_FACTS) {
                // Evict oldest non-profile fact first to preserve user identity.
                int evictIdx = 0;
                for (int i = 0; i < FACTS.size(); i++) {
                    if (!"profile".equals(FACTS.get(i).category)) {
                        evictIdx = i;
                        break;
                    }
                }
                FACTS.remove(evictIdx);
            }
            saveLocked();
        }
        return true;
    }

    public static int forgetMatching(Context ctx, String query) {
        ensureLoaded(ctx);
        if (query == null || query.trim().isEmpty()) return 0;
        String qNorm = normalizeText(query);
        List<String> qTerms = tokenize(query);
        int removed = 0;
        synchronized (LOCK) {
            for (int i = FACTS.size() - 1; i >= 0; i--) {
                MemoryFact f = FACTS.get(i);
                String fNorm = normalizeText(f.text);
                boolean hit = !qNorm.isEmpty() && fNorm.contains(qNorm);
                if (!hit && !qTerms.isEmpty()) {
                    List<String> fTerms = tokenize(f.text);
                    int matched = 0;
                    for (String qt : qTerms) {
                        for (String ft : fTerms) {
                            if (ft.equals(qt) || (qt.length() >= 4 && ft.startsWith(qt))) {
                                matched++;
                                break;
                            }
                        }
                    }
                    hit = matched > 0 && matched >= Math.max(1, (qTerms.size() + 1) / 2);
                }
                if (hit) {
                    FACTS.remove(i);
                    removed++;
                }
            }
            if (removed > 0) {
                saveLocked();
            }
        }
        return removed;
    }

    /**
     * Retrieves relevant facts formatted as compact bullet lines using BM25 + recency,
     * always prioritizing core {@code profile} entries within {@code maxChars}.
     */
    public static String retrieveRelevantFacts(Context ctx, String query, int maxFacts, int maxChars) {
        ensureLoaded(ctx);
        int limitFacts = Math.max(1, maxFacts);
        int limitChars = Math.max(64, maxChars);
        List<MemoryFact> snapshot;
        synchronized (LOCK) {
            if (FACTS.isEmpty()) return "";
            snapshot = new ArrayList<>(FACTS);
        }

        int n = snapshot.size();
        List<String> qTerms = tokenize(query);
        List<List<String>> docTokens = new ArrayList<>(n);
        Map<String, Integer> df = new HashMap<>();
        double avgLen = 0.0;
        for (int i = 0; i < n; i++) {
            MemoryFact f = snapshot.get(i);
            List<String> toks = tokenize(f.category + " " + f.text);
            docTokens.add(toks);
            avgLen += toks.size();
            if (!qTerms.isEmpty()) {
                Set<String> seen = new LinkedHashSet<>(toks);
                for (String qt : qTerms) {
                    if (seen.contains(qt)) {
                        df.put(qt, df.getOrDefault(qt, 0) + 1);
                    }
                }
            }
        }
        avgLen = Math.max(1.0, avgLen / Math.max(1, n));

        final double k1 = 1.4;
        final double b = 0.70;
        final double[] scores = new double[n];
        for (int i = 0; i < n; i++) {
            MemoryFact f = snapshot.get(i);
            double bm25 = 0.0;
            List<String> toks = docTokens.get(i);
            if (!qTerms.isEmpty() && !toks.isEmpty()) {
                Map<String, Integer> tf = new HashMap<>();
                for (String t : toks) {
                    tf.put(t, tf.getOrDefault(t, 0) + 1);
                }
                for (String qt : qTerms) {
                    int freq = tf.getOrDefault(qt, 0);
                    if (freq == 0) continue;
                    int docFreq = df.getOrDefault(qt, 0);
                    double idf = Math.log(1.0 + (n - docFreq + 0.5) / (docFreq + 0.5));
                    double denom = freq + k1 * (1.0 - b + b * (toks.size() / avgLen));
                    bm25 += idf * ((freq * (k1 + 1.0)) / denom);
                }
            }
            double recency = ((double) (i + 1)) / n;
            double profileBoost = "profile".equals(f.category) ? 1.25 : ("preference".equals(f.category) ? 0.35 : 0.0);
            scores[i] = bm25 + profileBoost + recency * 0.65;
        }

        List<Integer> order = new ArrayList<>(n);
        for (int i = 0; i < n; i++) order.add(i);
        Collections.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer bIdx) {
                return Double.compare(scores[bIdx], scores[a]);
            }
        });

        StringBuilder sb = new StringBuilder();
        int picked = 0;
        for (int idx : order) {
            if (picked >= limitFacts) break;
            MemoryFact f = snapshot.get(idx);
            String line = "- [" + f.category + "] " + f.text;
            int cost = line.length() + (sb.length() > 0 ? 1 : 0);
            if (sb.length() + cost > limitChars) {
                if (sb.length() == 0) {
                    int take = Math.max(12, limitChars - 1);
                    sb.append(line.substring(0, Math.min(line.length(), take))).append('…');
                    picked++;
                }
                continue;
            }
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
            picked++;
        }
        return sb.toString().trim();
    }

    public static List<MemoryFact> listFacts(Context ctx) {
        ensureLoaded(ctx);
        synchronized (LOCK) {
            return new ArrayList<>(FACTS);
        }
    }

    public static void clearAll(Context ctx) {
        ensureLoaded(ctx);
        final File target;
        synchronized (LOCK) {
            FACTS.clear();
            target = storeFile;
        }
        if (target != null) {
            IO_EXEC.execute(() -> {
                try {
                    if (target.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        target.delete();
                    }
                } catch (Throwable ignored) {}
            });
        }
    }

    public static int getCount(Context ctx) {
        ensureLoaded(ctx);
        synchronized (LOCK) {
            return FACTS.size();
        }
    }

    /**
     * Scans a user message for explicit RU/EN memory cues ("меня зовут ...", "запомни, что ...",
     * "remember that ...", "my name is ...") and captures them automatically.
     * Returns the saved fact text, or {@code null} if no explicit cue matched.
     */
    public static String captureExplicitCue(Context ctx, String userMessage) {
        if (userMessage == null || userMessage.trim().length() < 5) return null;
        String msg = userMessage.trim();
        String low = msg.toLowerCase(Locale.ROOT);
        // Never capture questions asking about memory, forgetting commands, or messaging commands.
        if (low.startsWith("как меня") || low.startsWith("забудь") || low.startsWith("forget ")
                || low.startsWith("что ты помнишь") || low.startsWith("what do you remember")
                || low.startsWith("напиши ") || low.startsWith("отправь ") || low.startsWith("передай ")
                || low.startsWith("скинь ") || low.startsWith("скажи ") || low.startsWith("спроси у ")
                || low.startsWith("send ") || low.startsWith("message ") || low.startsWith("dm ")) {
            return null;
        }

        Matcher ruName = RU_NAME.matcher(msg);
        if (ruName.find()) {
            String name = normalizeCapturedName(cleanCuePayload(ruName.group(1)));
            if (isValidCapturedName(name)) {
                String fact = "Имя пользователя: " + name;
                rememberFact(ctx, fact, "profile");
                return fact;
            }
        }
        Matcher enName = EN_NAME.matcher(msg);
        if (enName.find()) {
            String name = normalizeCapturedName(cleanCuePayload(enName.group(1)));
            if (isValidCapturedName(name)) {
                String fact = "User name: " + name;
                rememberFact(ctx, fact, "profile");
                return fact;
            }
        }
        Matcher ruRem = RU_REMEMBER.matcher(msg);
        if (ruRem.find()) {
            String body = cleanCuePayload(ruRem.group(1));
            if (body.length() >= 4 && !body.endsWith("?")) {
                rememberFact(ctx, body, inferCategory(body));
                return body;
            }
        }
        Matcher enRem = EN_REMEMBER.matcher(msg);
        if (enRem.find()) {
            String body = cleanCuePayload(enRem.group(1));
            if (body.length() >= 4 && !body.endsWith("?")) {
                rememberFact(ctx, body, inferCategory(body));
                return body;
            }
        }
        return null;
    }

    private static String normalizeCapturedName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int sp = s.indexOf(' ');
        if (sp > 0) {
            String w1 = s.substring(0, sp).trim();
            String w2 = s.substring(sp + 1).trim();
            if (INVALID_NAME_WORDS.contains(w2.toLowerCase(Locale.ROOT))) {
                return w1;
            }
        }
        return s;
    }

    private static boolean isValidCapturedName(String name) {
        if (name == null || name.length() < 2 || name.length() > 40) return false;
        String[] parts = name.trim().split("\\s+");
        for (String part : parts) {
            String pl = part.toLowerCase(Locale.ROOT);
            if (pl.length() < 2 || INVALID_NAME_WORDS.contains(pl)) {
                return false;
            }
        }
        return true;
    }

    private static String cleanCuePayload(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
        while (s.endsWith(".") || s.endsWith(",") || s.endsWith(";") || s.endsWith(":")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        if ((s.startsWith("«") && s.endsWith("»")) || (s.startsWith("\"") && s.endsWith("\""))) {
            if (s.length() > 2) s = s.substring(1, s.length() - 1).trim();
        }
        return sanitizeFact(s);
    }

    private static String sanitizeFact(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
        if (s.length() > MAX_FACT_LEN) {
            s = s.substring(0, MAX_FACT_LEN - 1).trim() + "…";
        }
        return s;
    }

    private static String inferCategory(String fact) {
        String l = fact.toLowerCase(Locale.ROOT);
        if (containsAny(l, "имя ", "зовут ", "живу ", "мой город", "мне ", "лет", "user name", "i live", "i am ")) {
            return "profile";
        }
        if (containsAny(l, "люблю", "предпочитаю", "не люблю", "нравится", "хочу получать", "prefer", "like ", "hate ")) {
            return "preference";
        }
        if (containsAny(l, "проект", "репозитор", "приложен", "работаю над", "код ", "colgram", "project", "app ", "repo")) {
            return "project";
        }
        if (containsAny(l, "друг", "подруг", "жена", "муж", "брат", "сестр", "мама", "папа", "коллег", "босс", "contact", "friend", "boss", "wife")) {
            return "contact";
        }
        return "fact";
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }

    private static String normalizeText(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{Nd}]+", " ").trim();
    }

    private static List<String> tokenize(String text) {
        if (text == null || text.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        Matcher m = TOKEN_PAT.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String tok = m.group();
            if (tok.length() >= 2) {
                out.add(tok);
            }
        }
        return out;
    }

    private static void saveLocked() {
        if (storeFile == null) return;
        final File target = storeFile;
        final List<MemoryFact> snapshot = new ArrayList<>(FACTS);
        IO_EXEC.execute(() -> writeSnapshotToDisk(target, snapshot));
    }

    private static final byte[] MEM_ENC_MAGIC = {'C', 'G', 'A', 'I', 'M', '1'};
    private static final String MEM_KS_ALIAS = "colgram_ai_store_aes256_v1";

    private static boolean isSealedMemoryPayload(byte[] data) {
        if (data == null || data.length <= MEM_ENC_MAGIC.length + 1 + 12 + 16) return false;
        for (int i = 0; i < MEM_ENC_MAGIC.length; i++) {
            if (data[i] != MEM_ENC_MAGIC[i]) return false;
        }
        return true;
    }

    private static javax.crypto.SecretKey getOrCreateMemoryKey() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) return null;
            java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(MEM_KS_ALIAS)) {
                java.security.KeyStore.Entry entry = ks.getEntry(MEM_KS_ALIAS, null);
                if (entry instanceof java.security.KeyStore.SecretKeyEntry) {
                    return ((java.security.KeyStore.SecretKeyEntry) entry).getSecretKey();
                }
            }
            javax.crypto.KeyGenerator kg = javax.crypto.KeyGenerator.getInstance(
                    android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new android.security.keystore.KeyGenParameterSpec.Builder(
                    MEM_KS_ALIAS,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                            | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            return kg.generateKey();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] sealMemoryPayload(byte[] plainUtf8) {
        try {
            javax.crypto.SecretKey key = getOrCreateMemoryKey();
            if (key == null) return null;
            ByteArrayOutputStream gzOut = new ByteArrayOutputStream(Math.max(128, plainUtf8.length / 2));
            try (GZIPOutputStream gzos = new GZIPOutputStream(gzOut)) {
                gzos.write(plainUtf8);
                gzos.finish();
            }
            byte[] gz = gzOut.toByteArray();
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length == 0 || iv.length > 32) return null;
            byte[] ct = cipher.doFinal(gz);
            ByteArrayOutputStream out = new ByteArrayOutputStream(MEM_ENC_MAGIC.length + 1 + iv.length + ct.length);
            out.write(MEM_ENC_MAGIC);
            out.write(iv.length);
            out.write(iv);
            out.write(ct);
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] unsealMemoryPayload(byte[] sealed) {
        try {
            if (!isSealedMemoryPayload(sealed)) return null;
            javax.crypto.SecretKey key = getOrCreateMemoryKey();
            if (key == null) return null;
            int ivLen = sealed[MEM_ENC_MAGIC.length] & 0xFF;
            int ctOff = MEM_ENC_MAGIC.length + 1 + ivLen;
            if (ivLen <= 0 || ctOff >= sealed.length) return null;
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, new javax.crypto.spec.GCMParameterSpec(128, sealed, MEM_ENC_MAGIC.length + 1, ivLen));
            byte[] gz = cipher.doFinal(sealed, ctOff, sealed.length - ctOff);
            try (GZIPInputStream gzis = new GZIPInputStream(new java.io.ByteArrayInputStream(gz));
                 ByteArrayOutputStream baos = new ByteArrayOutputStream(1024)) {
                byte[] buf = new byte[4096];
                int total = 0;
                int n;
                while ((n = gzis.read(buf)) != -1) {
                    total += n;
                    if (total > 256 * 1024) break;
                    baos.write(buf, 0, n);
                }
                return baos.toByteArray();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeSnapshotToDisk(File target, List<MemoryFact> snapshot) {
        if (target == null) return;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        StringBuilder json = new StringBuilder(Math.max(128, snapshot.size() * 96));
        json.append('[');
        for (int i = 0; i < snapshot.size(); i++) {
            MemoryFact f = snapshot.get(i);
            if (i > 0) json.append(',');
            json.append("{\"c\":\"").append(jsonEscape(f.category))
                    .append("\",\"t\":\"").append(jsonEscape(f.text))
                    .append("\",\"ts\":").append(f.timestampMs).append('}');
        }
        json.append(']');

        byte[] plainBytes = json.toString().getBytes(StandardCharsets.UTF_8);
        byte[] sealed = sealMemoryPayload(plainBytes);
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try {
            if (sealed != null) {
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(sealed);
                    fos.flush();
                }
            } else {
                try (FileOutputStream fos = new FileOutputStream(tmp);
                     GZIPOutputStream gzos = new GZIPOutputStream(new BufferedOutputStream(fos))) {
                    gzos.write(plainBytes);
                    gzos.finish();
                }
            }
            if (!tmp.renameTo(target)) {
                if (target.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                }
                if (!tmp.renameTo(target)) {
                    try (FileInputStream fis = new FileInputStream(tmp);
                         FileOutputStream fos = new FileOutputStream(target)) {
                        byte[] buf = new byte[4096];
                        int r;
                        while ((r = fis.read(buf)) != -1) fos.write(buf, 0, r);
                    }
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        } catch (Throwable ignored) {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static void flushPendingWrites() {
        if ("koliti-memory-store-io".equals(Thread.currentThread().getName())) {
            return;
        }
        try {
            IO_EXEC.submit(() -> {}).get(2_000L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}
    }

    private static void loadLocked() {
        FACTS.clear();
        if (storeFile == null || !storeFile.isFile() || storeFile.length() == 0L) {
            return;
        }
        try {
            byte[] fileBytes;
            try (FileInputStream fis = new FileInputStream(storeFile);
                 ByteArrayOutputStream rawOut = new ByteArrayOutputStream((int) Math.min(Math.max(256L, storeFile.length()), 262144L))) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = fis.read(buf)) != -1) rawOut.write(buf, 0, n);
                fileBytes = rawOut.toByteArray();
            }
            byte[] plain = null;
            boolean migratedFromPlain = false;
            if (isSealedMemoryPayload(fileBytes)) {
                plain = unsealMemoryPayload(fileBytes);
            } else {
                try (GZIPInputStream gzis = new GZIPInputStream(new java.io.ByteArrayInputStream(fileBytes));
                     ByteArrayOutputStream baos = new ByteArrayOutputStream(1024)) {
                    byte[] buf = new byte[4096];
                    int total = 0;
                    int n;
                    while ((n = gzis.read(buf)) != -1) {
                        total += n;
                        if (total > 256 * 1024) break;
                        baos.write(buf, 0, n);
                    }
                    plain = baos.toByteArray();
                    migratedFromPlain = plain.length > 0;
                }
            }
            if (plain == null || plain.length == 0) {
                FACTS.clear();
                return;
            }
            String json = new String(plain, StandardCharsets.UTF_8);
            parseFactsJsonArray(json, FACTS);
            if (migratedFromPlain && !FACTS.isEmpty()) {
                saveLocked();
            }
        } catch (Throwable ignored) {
            FACTS.clear();
        }
    }

    private static void parseFactsJsonArray(String json, List<MemoryFact> out) {
        if (json == null || json.isEmpty()) return;
        int[] idx = {0};
        skipWs(json, idx);
        if (idx[0] >= json.length() || json.charAt(idx[0]) != '[') return;
        idx[0]++;
        while (idx[0] < json.length() && out.size() < MAX_FACTS) {
            skipWs(json, idx);
            if (idx[0] >= json.length()) break;
            char c = json.charAt(idx[0]);
            if (c == ']') break;
            if (c == ',') { idx[0]++; continue; }
            if (c != '{') break;
            idx[0]++;
            String cat = "fact";
            String text = "";
            long ts = 0L;
            while (idx[0] < json.length()) {
                skipWs(json, idx);
                if (idx[0] >= json.length()) break;
                char oc = json.charAt(idx[0]);
                if (oc == '}') { idx[0]++; break; }
                if (oc == ',') { idx[0]++; continue; }
                if (oc != '"') break;
                String key = readJsonString(json, idx);
                skipWs(json, idx);
                if (idx[0] >= json.length() || json.charAt(idx[0]) != ':') break;
                idx[0]++;
                skipWs(json, idx);
                if (idx[0] >= json.length()) break;
                char vc = json.charAt(idx[0]);
                if (vc == '"') {
                    String val = readJsonString(json, idx);
                    if ("c".equals(key)) cat = val;
                    else if ("t".equals(key)) text = sanitizeFact(val);
                } else {
                    int numStart = idx[0];
                    while (idx[0] < json.length()) {
                        char nc = json.charAt(idx[0]);
                        if (nc == ',' || nc == '}' || nc == ' ' || nc == '\t' || nc == '\r' || nc == '\n') break;
                        idx[0]++;
                    }
                    if ("ts".equals(key)) {
                        try { ts = Long.parseLong(json.substring(numStart, idx[0]).trim()); } catch (NumberFormatException ignored) {}
                    }
                }
            }
            if (!text.isEmpty()) {
                out.add(new MemoryFact(cat, text, ts));
            }
        }
    }

    private static void skipWs(String s, int[] idx) {
        while (idx[0] < s.length()) {
            char c = s.charAt(idx[0]);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') idx[0]++;
            else break;
        }
    }

    private static String readJsonString(String s, int[] idx) {
        if (idx[0] >= s.length() || s.charAt(idx[0]) != '"') return "";
        idx[0]++;
        StringBuilder sb = new StringBuilder();
        while (idx[0] < s.length()) {
            char c = s.charAt(idx[0]++);
            if (c == '"') return sb.toString();
            if (c == '\\' && idx[0] < s.length()) {
                char nxt = s.charAt(idx[0]++);
                switch (nxt) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u':
                        if (idx[0] + 4 <= s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(idx[0], idx[0] + 4), 16));
                                idx[0] += 4;
                            } catch (NumberFormatException ignored) {}
                        }
                        break;
                    default: sb.append(nxt); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String jsonEscape(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        return out.toString();
    }

    private static String jsonUnescape(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char nxt = s.charAt(i + 1);
                switch (nxt) {
                    case '"': out.append('"'); i++; break;
                    case '\\': out.append('\\'); i++; break;
                    case '/': out.append('/'); i++; break;
                    case 'n': out.append('\n'); i++; break;
                    case 'r': out.append('\r'); i++; break;
                    case 't': out.append('\t'); i++; break;
                    case 'u':
                        if (i + 5 < s.length()) {
                            try {
                                out.append((char) Integer.parseInt(s.substring(i + 2, i + 6), 16));
                                i += 5;
                                break;
                            } catch (NumberFormatException ignored) {}
                        }
                        out.append(c);
                        break;
                    default: out.append(nxt); i++; break;
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}

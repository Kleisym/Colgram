package org.colgram.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java version comparison, ABI asset selection, upstream Telegram tag comparison,
 * and SHA-256 verification helpers for Colgram OTA updates.
 * Kept free of Android framework imports so it runs directly in host JVM tests as well as on device.
 */
public final class ColgramUpdatePolicy {

    private static final Pattern DOTTED_VERSION_PATTERN = Pattern.compile("(\\d+(?:\\.\\d+)+)");
    private static final Pattern SINGLE_NUMBER_PATTERN = Pattern.compile("(?:^|\\s)v?(\\d+)(?:$|\\s)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOCAL_STAMP_PATTERN = Pattern.compile("-colgram\\.\\d{8}-\\d{4}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LOCAL_SUFFIX_PATTERN = Pattern.compile("-colgram\\.local$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CI_BUILD_PATTERN = Pattern.compile("(?:^|[._\\-\\s])ci(\\d+)(?:$|[^0-9])", Pattern.CASE_INSENSITIVE);
    private static final Pattern BUILD_WORD_PATTERN = Pattern.compile("\\bbuild\\s*#?\\s*(\\d+)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRAILING_BUILD_PATTERN = Pattern.compile("(?:[._-]ci|[-_])(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern COMMIT_UPDATE_VERSION_PATTERN = Pattern.compile("\\bupdate\\s+to\\s+(\\d+(?:\\.\\d+)+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern GRADLE_VERSION_NAME_PATTERN = Pattern.compile("(?m)^\\s*APP_VERSION_NAME\\s*=\\s*([^\\r\\n#]+)");
    private static final Pattern SHA256_PATTERN = Pattern.compile("(?:^|[^0-9a-fA-F])([0-9a-fA-F]{64})(?:$|[^0-9a-fA-F])");

    public static final int DEFAULT_PARALLEL_CHUNKS = 4;
    public static final long MIN_PARALLEL_BYTES = 1024L * 1024L;
    private static final int SHA_BUFFER_BYTES = 262144;
    private static volatile Boolean cachedKolitiRuntimePresent;
    private static final Pattern ATOM_ENTRY_PATTERN = Pattern.compile("<entry\\b[^>]*>(.*?)</entry>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern ATOM_TITLE_PATTERN = Pattern.compile("<title\\b[^>]*>(.*?)</title>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern ATOM_UPDATED_PATTERN = Pattern.compile("<updated\\b[^>]*>(.*?)</updated>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern ATOM_ID_PATTERN = Pattern.compile("<id\\b[^>]*>(.*?)</id>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern ATOM_LINK_HREF_PATTERN = Pattern.compile("<link\\b[^>]*\\bhref\\s*=\\s*\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);

    public static final class AtomReleaseEntry {
        public final String tag;
        public final String title;
        public final String updatedDate;
        public final String htmlUrl;

        public AtomReleaseEntry(String tag, String title, String updatedDate, String htmlUrl) {
            this.tag = tag == null ? "" : tag;
            this.title = title == null ? "" : title;
            this.updatedDate = updatedDate == null ? "" : updatedDate;
            this.htmlUrl = htmlUrl == null ? "" : htmlUrl;
        }
    }

    public static final class ApkAsset {
        public final String name;
        public final String downloadUrl;
        public final long sizeBytes;

        public ApkAsset(String name, String downloadUrl) {
            this(name, downloadUrl, -1L);
        }

        public ApkAsset(String name, String downloadUrl, long sizeBytes) {
            this.name = name == null ? "" : name;
            this.downloadUrl = downloadUrl == null ? "" : downloadUrl;
            this.sizeBytes = sizeBytes > 0L ? sizeBytes : -1L;
        }
    }

    public static final class ChunkRange {
        public final int index;
        public final long start;
        public final long end;

        public ChunkRange(int index, long start, long end) {
            this.index = index;
            this.start = start;
            this.end = end;
        }

        public long length() {
            return end >= start ? (end - start + 1L) : 0L;
        }
    }

    private ColgramUpdatePolicy() {}

    /** Parses numeric dotted version segments safely from a tag or version string. */
    public static int[] parseSemver(String version) {
        if (version == null || version.trim().isEmpty()) {
            return new int[0];
        }
        String trimmed = version.trim();
        Matcher dotted = DOTTED_VERSION_PATTERN.matcher(trimmed);
        if (dotted.find()) {
            String[] parts = dotted.group(1).split("\\.");
            int[] out = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                out[i] = parsePositiveIntBounded(parts[i]);
            }
            return out;
        }
        Matcher single = SINGLE_NUMBER_PATTERN.matcher(trimmed);
        if (single.find()) {
            return new int[] { parsePositiveIntBounded(single.group(1)) };
        }
        return new int[0];
    }

    /** Compares two version/tag strings numerically (>0 if a > b, 0 if equal, <0 if a < b). */
    public static int compareSemver(String a, String b) {
        int[] va = parseSemver(a);
        int[] vb = parseSemver(b);
        int maxLen = Math.max(va.length, vb.length);
        for (int i = 0; i < maxLen; i++) {
            int na = i < va.length ? va[i] : 0;
            int nb = i < vb.length ? vb[i] : 0;
            if (na != nb) {
                return Integer.compare(na, nb);
            }
        }
        return 0;
    }

    /** Returns true strictly when remoteTag represents a newer build than currentVersion. */
    public static boolean isNewerTag(String remoteTag, String currentVersion) {
        if (remoteTag == null || remoteTag.trim().isEmpty()) {
            return false;
        }
        if (currentVersion == null || currentVersion.trim().isEmpty()) {
            return true;
        }
        boolean currentHasDotted = DOTTED_VERSION_PATTERN.matcher(currentVersion.trim()).find();
        boolean remoteHasDotted = DOTTED_VERSION_PATTERN.matcher(remoteTag.trim()).find();
        // Legacy/SHA-only release tags (e.g. colgram-f2908b1-98) must never override a semver build.
        if (currentHasDotted && !remoteHasDotted) {
            return false;
        }
        int cmp = compareSemver(remoteTag, currentVersion);
        if (cmp != 0) {
            return cmp > 0;
        }
        int remoteBuild = extractBuildNumber(remoteTag);
        int currentBuild = extractBuildNumber(currentVersion);
        return remoteBuild >= 0 && currentBuild >= 0 && remoteBuild > currentBuild;
    }

    /** Compares two Colgram release tags/versions by semver first and CI build number second. */
    public static int compareReleaseTags(String a, String b) {
        boolean aEmpty = a == null || a.trim().isEmpty();
        boolean bEmpty = b == null || b.trim().isEmpty();
        if (aEmpty && bEmpty) return 0;
        if (aEmpty) return -1;
        if (bEmpty) return 1;
        boolean aDotted = DOTTED_VERSION_PATTERN.matcher(a.trim()).find();
        boolean bDotted = DOTTED_VERSION_PATTERN.matcher(b.trim()).find();
        if (aDotted != bDotted) {
            return aDotted ? 1 : -1;
        }
        int cmp = compareSemver(a, b);
        if (cmp != 0) return cmp;
        int buildA = extractBuildNumber(a);
        int buildB = extractBuildNumber(b);
        return Integer.compare(buildA, buildB);
    }

    /** Returns true when remoteTag and currentVersion represent the exact same Colgram release & CI build. */
    public static boolean isSameReleaseTag(String remoteTag, String currentVersion) {
        if (remoteTag == null || remoteTag.trim().isEmpty()
                || currentVersion == null || currentVersion.trim().isEmpty()) {
            return false;
        }
        if (!DOTTED_VERSION_PATTERN.matcher(remoteTag.trim()).find()
                || !DOTTED_VERSION_PATTERN.matcher(currentVersion.trim()).find()) {
            return false;
        }
        if (compareSemver(remoteTag, currentVersion) != 0) {
            return false;
        }
        int rb = extractBuildNumber(remoteTag);
        int cb = extractBuildNumber(currentVersion);
        return rb >= 0 && cb >= 0 && rb == cb;
    }

    /** Pure flavor check: Koliti edition is active only when build flag AND Koliti classes are both present. */
    public static boolean isKolitiRuntimeFlavor(boolean buildFlagEnabled, boolean kolitiClassPresent) {
        return buildFlagEnabled && kolitiClassPresent;
    }

    /** Detects whether the currently running APK is the Koliti AI edition or the standard Main edition. */
    public static boolean detectKolitiEdition() {
        if (!ColgramBuildFlags.KOLITI_ENABLED) {
            return false;
        }
        Boolean cached = cachedKolitiRuntimePresent;
        if (cached == null) {
            boolean present = false;
            ClassLoader cl = ColgramUpdatePolicy.class.getClassLoader();
            try {
                Class.forName("org.colgram.core.ColgramKolitiVoice", false, cl);
                present = true;
            } catch (Throwable ignored) {
                try {
                    Class.forName("org.colgram.core.ColgramAiEngine", false, cl);
                    present = true;
                } catch (Throwable ignored2) {}
            }
            cached = present;
            cachedKolitiRuntimePresent = cached;
        }
        return isKolitiRuntimeFlavor(ColgramBuildFlags.KOLITI_ENABLED, cached);
    }

    /** Extracts the first 64-character lowercase SHA-256 hex digest from release notes or .sha256 text. */
    public static String extractSha256FromText(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        Matcher m = SHA256_PATTERN.matcher(text);
        if (m.find()) {
            return m.group(1).toLowerCase(Locale.US);
        }
        return null;
    }

    /**
     * Extracts the SHA-256 hex digest matching a specific APK asset name in multi-APK release notes
     * or SHA256SUMS.txt, falling back to the first SHA-256 only when the text does not appear to
     * describe a different APK asset.
     */
    public static String extractSha256FromText(String text, String assetName) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        if (assetName != null && !assetName.trim().isEmpty()) {
            String needle = assetName.trim().toLowerCase(Locale.US);
            String[] lines = text.split("\\r?\\n");
            for (String line : lines) {
                if (line == null) continue;
                String lowLine = line.toLowerCase(Locale.US);
                int idx = lowLine.indexOf(needle);
                if (idx >= 0) {
                    boolean leftOk = idx == 0 || !isAssetTokenChar(lowLine.charAt(idx - 1));
                    int end = idx + needle.length();
                    boolean rightOk = end >= lowLine.length() || !isAssetTokenChar(lowLine.charAt(end));
                    if (leftOk && rightOk) {
                        Matcher m = SHA256_PATTERN.matcher(line);
                        if (m.find()) {
                            return m.group(1).toLowerCase(Locale.US);
                        }
                    }
                }
            }
            if (text.toLowerCase(Locale.US).contains(".apk")) {
                return null;
            }
        }
        return extractSha256FromText(text);
    }

    private static boolean isAssetTokenChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.';
    }

    /** Computes lowercase SHA-256 hex digest of an in-memory byte array. */
    public static String sha256Hex(byte[] data) {
        if (data == null) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return bytesToHex(digest.digest(data));
        } catch (Exception e) {
            return null;
        }
    }

    /** Computes lowercase SHA-256 hex digest of a file on disk using 256 KB buffered I/O. */
    public static String sha256Hex(File file) {
        if (file == null || !file.isFile()) return null;
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[SHA_BUFFER_BYTES];
            int read;
            while ((read = in.read(buf)) != -1) {
                digest.update(buf, 0, read);
            }
            return bytesToHex(digest.digest());
        } catch (Exception e) {
            return null;
        }
    }

    /** Returns true when remote upstream Telegram tag carries a strictly higher base semver than localVersion. */
    public static boolean isUpstreamTelegramNewer(String localVersion, String upstreamTag) {
        if (upstreamTag == null || upstreamTag.trim().isEmpty()) return false;
        if (localVersion == null || localVersion.trim().isEmpty()) return true;
        return compareSemver(upstreamTag, localVersion) > 0;
    }

    /** Returns true when an APK asset filename identifies a Koliti-bundled edition. */
    public static boolean isKolitiApkName(String assetName) {
        if (assetName == null) return false;
        String low = assetName.trim().toLowerCase(Locale.US);
        return low.endsWith(".apk") && low.contains("koliti");
    }

    /** Picks the best APK asset matching the running edition (when edition-split assets exist) and device ABIs. */
    public static ApkAsset pickBestApkAsset(List<ApkAsset> assets, String[] supportedAbis) {
        if (assets == null || assets.isEmpty()) return null;
        boolean hasKolitiAsset = false;
        for (ApkAsset asset : assets) {
            if (asset != null && !asset.downloadUrl.isEmpty() && isKolitiApkName(asset.name)) {
                hasKolitiAsset = true;
                break;
            }
        }
        if (hasKolitiAsset) {
            return pickBestApkAsset(assets, supportedAbis, detectKolitiEdition());
        }
        return pickBestByAbi(assets, supportedAbis);
    }

    /**
     * Picks the best APK asset strictly for the requested edition:
     * preferKoliti=false -> Main APK without Koliti;
     * preferKoliti=true  -> Koliti-bundled APK.
     */
    public static ApkAsset pickBestApkAsset(List<ApkAsset> assets, String[] supportedAbis, boolean preferKoliti) {
        if (assets == null || assets.isEmpty()) return null;
        java.util.ArrayList<ApkAsset> matchingEdition = new java.util.ArrayList<>(assets.size());
        for (ApkAsset asset : assets) {
            if (asset == null || asset.downloadUrl.isEmpty()) continue;
            String low = asset.name.toLowerCase(Locale.US);
            if (!low.endsWith(".apk")) continue;
            if (isKolitiApkName(low) == preferKoliti) {
                matchingEdition.add(asset);
            }
        }
        return pickBestByAbi(matchingEdition, supportedAbis);
    }

    private static ApkAsset pickBestByAbi(List<ApkAsset> assets, String[] supportedAbis) {
        if (assets == null || assets.isEmpty()) return null;
        if (supportedAbis != null) {
            for (String abi : supportedAbis) {
                if (abi == null || abi.trim().isEmpty()) continue;
                String abiLow = abi.trim().toLowerCase(Locale.US);
                for (ApkAsset asset : assets) {
                    if (asset == null || asset.downloadUrl.isEmpty()) continue;
                    String low = asset.name.toLowerCase(Locale.US);
                    if (low.endsWith(".apk") && low.contains(abiLow)) {
                        return asset;
                    }
                }
            }
        }
        ApkAsset universal = null;
        ApkAsset firstValid = null;
        for (ApkAsset asset : assets) {
            if (asset == null || asset.downloadUrl.isEmpty()) continue;
            String low = asset.name.toLowerCase(Locale.US);
            if (!low.endsWith(".apk")) continue;
            if (firstValid == null) firstValid = asset;
            boolean hasSpecificAbi = low.contains("arm64-v8a")
                    || low.contains("armeabi-v7a")
                    || low.contains("x86_64")
                    || low.contains("x86");
            if (universal == null && (low.contains("universal")
                    || low.contains("afat")
                    || low.contains("colgram-signed-release")
                    || !hasSpecificAbi)) {
                universal = asset;
            }
        }
        return universal != null ? universal : firstValid;
    }

    /**
     * Parses GitHub Atom feed XML ({@code releases.atom} or {@code tags.atom}) into ordered
     * release/tag entries without relying on {@code api.github.com} (which enforces a 60 req/hr
     * unauthenticated rate limit per exit IP). Pure JVM, zero external XML dependencies.
     */
    public static List<AtomReleaseEntry> parseGithubAtomEntries(String xml) {
        java.util.ArrayList<AtomReleaseEntry> out = new java.util.ArrayList<>();
        if (xml == null || xml.isEmpty()) {
            return out;
        }
        java.util.LinkedHashSet<String> seenTags = new java.util.LinkedHashSet<>();
        Matcher entryMatcher = ATOM_ENTRY_PATTERN.matcher(xml);
        while (entryMatcher.find()) {
            String block = entryMatcher.group(1);
            if (block == null || block.isEmpty()) continue;

            String htmlUrl = "";
            String tag = "";
            Matcher linkMatcher = ATOM_LINK_HREF_PATTERN.matcher(block);
            while (linkMatcher.find()) {
                String href = unescapeXmlEntities(linkMatcher.group(1)).trim();
                if (href.isEmpty()) continue;
                if (htmlUrl.isEmpty()) {
                    htmlUrl = href;
                }
                int tagMarker = href.indexOf("/releases/tag/");
                if (tagMarker >= 0) {
                    htmlUrl = href;
                    tag = urlDecodeTagSegment(href.substring(tagMarker + "/releases/tag/".length()));
                    break;
                }
            }

            String title = "";
            Matcher titleMatcher = ATOM_TITLE_PATTERN.matcher(block);
            if (titleMatcher.find()) {
                title = stripXmlTagsAndDecode(titleMatcher.group(1)).trim();
            }

            if (tag.isEmpty()) {
                Matcher idMatcher = ATOM_ID_PATTERN.matcher(block);
                if (idMatcher.find()) {
                    String idVal = stripXmlTagsAndDecode(idMatcher.group(1)).trim();
                    int slash = idVal.lastIndexOf('/');
                    if (slash >= 0 && slash + 1 < idVal.length()) {
                        String tail = idVal.substring(slash + 1).trim();
                        if (!tail.isEmpty() && !tail.contains(":")) {
                            tag = urlDecodeTagSegment(tail);
                        }
                    }
                }
            }
            if (tag.isEmpty() && !title.isEmpty()) {
                tag = title;
            }
            if (tag.isEmpty() || !seenTags.add(tag)) {
                continue;
            }

            String updatedDate = "";
            Matcher updatedMatcher = ATOM_UPDATED_PATTERN.matcher(block);
            if (updatedMatcher.find()) {
                String rawDate = stripXmlTagsAndDecode(updatedMatcher.group(1)).trim();
                updatedDate = rawDate.length() >= 10 ? rawDate.substring(0, 10) : rawDate;
            }

            out.add(new AtomReleaseEntry(tag, title.isEmpty() ? tag : title, updatedDate, htmlUrl));
        }
        return out;
    }

    /** Returns true when a Colgram release tag looks like an installable app build (not model-pack tags). */
    public static boolean isColgramAppReleaseTag(String tag) {
        if (tag == null) return false;
        String clean = tag.trim();
        if (clean.isEmpty()) return false;
        String low = clean.toLowerCase(Locale.US);
        if (low.contains("models")) return false;
        return DOTTED_VERSION_PATTERN.matcher(clean).find();
    }

    /** Computes the canonical Colgram APK asset filename for a release tag and edition. */
    public static String expectedReleaseApkName(String tag, boolean kolitiEnabled) {
        String baseVer = extractDottedVersion(tag);
        if (baseVer == null || baseVer.isEmpty()) {
            return kolitiEnabled ? "Colgram-Koliti.apk" : "Colgram.apk";
        }
        return kolitiEnabled
                ? ("Colgram-" + baseVer + "-Koliti.apk")
                : ("Colgram-" + baseVer + ".apk");
    }

    /** Builds a deterministic GitHub release asset download URL for fallback when API JSON is unavailable. */
    public static String buildGithubReleaseAssetUrl(String repo, String tag, String assetName) {
        if (repo == null || repo.trim().isEmpty() || tag == null || tag.trim().isEmpty()
                || assetName == null || assetName.trim().isEmpty()) {
            return "";
        }
        String cleanRepo = repo.trim();
        while (cleanRepo.startsWith("/")) cleanRepo = cleanRepo.substring(1);
        while (cleanRepo.endsWith("/")) cleanRepo = cleanRepo.substring(0, cleanRepo.length() - 1);
        return "https://github.com/" + cleanRepo + "/releases/download/"
                + urlEncodeTagSegment(tag.trim()) + "/" + assetName.trim();
    }

    private static String extractDottedVersion(String text) {
        if (text == null) return null;
        Matcher m = DOTTED_VERSION_PATTERN.matcher(text.trim());
        return m.find() ? m.group(1) : null;
    }

    private static String stripXmlTagsAndDecode(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String noCdata = raw.replace("<![CDATA[", "").replace("]]>", "");
        String noTags = noCdata.replaceAll("<[^>]+>", "");
        return unescapeXmlEntities(noTags);
    }

    private static String unescapeXmlEntities(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'");
    }

    private static String urlDecodeTagSegment(String seg) {
        if (seg == null) return "";
        String clean = seg;
        int q = clean.indexOf('?');
        if (q >= 0) clean = clean.substring(0, q);
        int h = clean.indexOf('#');
        if (h >= 0) clean = clean.substring(0, h);
        try {
            return java.net.URLDecoder.decode(clean, "UTF-8").trim();
        } catch (Exception e) {
            return clean.trim();
        }
    }

    private static String urlEncodeTagSegment(String seg) {
        if (seg == null) return "";
        try {
            return java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return seg;
        }
    }

    private static int parsePositiveIntBounded(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return Integer.MAX_VALUE;
        }
    }

    /** Extracts a GitHub release tag from a /releases/latest redirect Location URL or HTML link. */
    public static String extractTagFromReleaseLocation(String locationUrl) {
        if (locationUrl == null || locationUrl.trim().isEmpty()) {
            return "";
        }
        String clean = locationUrl.trim();
        int idx = clean.indexOf("/releases/tag/");
        if (idx < 0) {
            return "";
        }
        String tail = clean.substring(idx + "/releases/tag/".length());
        int slash = tail.indexOf('/');
        if (slash >= 0) {
            tail = tail.substring(0, slash);
        }
        return urlDecodeTagSegment(tail);
    }

    /** Extracts upstream Telegram APP_VERSION_NAME from gradle.properties text. */
    public static String parseUpstreamVersionFromGradleProperties(String content) {
        if (content == null || content.isEmpty()) return null;
        Matcher m = GRADLE_VERSION_NAME_PATTERN.matcher(content);
        if (!m.find()) return null;
        String val = m.group(1).trim();
        int dash = val.indexOf("-colgram.");
        if (dash > 0) val = val.substring(0, dash).trim();
        return extractDottedVersion(val);
    }

    /** Extracts upstream Telegram version from DrKLO/Telegram commit titles like "update to 13.4.6 (7412)". */
    public static String parseCommitUpdateVersion(String commitMessage) {
        if (commitMessage == null || commitMessage.isEmpty()) return null;
        int nl = commitMessage.indexOf('\n');
        String firstLine = (nl >= 0 ? commitMessage.substring(0, nl) : commitMessage).trim();
        Matcher m = COMMIT_UPDATE_VERSION_PATTERN.matcher(firstLine);
        return m.find() ? m.group(1) : null;
    }

    /** Partitions [0, totalBytes - 1] into up to maxChunks non-overlapping contiguous byte ranges. */
    public static List<ChunkRange> computeChunkRanges(long totalBytes, int maxChunks) {
        return computeChunkRanges(totalBytes, maxChunks, MIN_PARALLEL_BYTES / DEFAULT_PARALLEL_CHUNKS);
    }

    /** Partitions [0, totalBytes - 1] into non-overlapping contiguous byte ranges respecting minChunkBytes. */
    public static List<ChunkRange> computeChunkRanges(long totalBytes, int maxChunks, long minChunkBytes) {
        java.util.ArrayList<ChunkRange> out = new java.util.ArrayList<>();
        if (totalBytes <= 0L) {
            return out;
        }
        long safeMin = Math.max(1L, minChunkBytes);
        int boundedMax = Math.max(1, Math.min(maxChunks, 16));
        int count = (int) Math.min(boundedMax, Math.max(1L, totalBytes / safeMin));
        if (count <= 1) {
            out.add(new ChunkRange(0, 0L, totalBytes - 1L));
            return out;
        }
        long baseSize = totalBytes / count;
        long remainder = totalBytes % count;
        long cursor = 0L;
        for (int i = 0; i < count; i++) {
            long len = baseSize + (i < remainder ? 1L : 0L);
            long end = cursor + len - 1L;
            out.add(new ChunkRange(i, cursor, end));
            cursor = end + 1L;
        }
        return out;
    }

    /** Parses total byte length from an HTTP Content-Range header (e.g. "bytes 0-0/226529094"). */
    public static long parseContentRangeTotal(String contentRange, long existingLen, long contentLength) {
        if (contentRange != null) {
            int slash = contentRange.lastIndexOf('/');
            if (slash > 0 && slash + 1 < contentRange.length()) {
                String tail = contentRange.substring(slash + 1).trim();
                if (!"*".equals(tail)) {
                    try {
                        long parsed = Long.parseLong(tail);
                        if (parsed > 0L) return parsed;
                    } catch (Throwable ignored) {}
                }
            }
        }
        return contentLength > 0L ? (Math.max(0L, existingLen) + contentLength) : -1L;
    }

    /** Returns true when HTTP status/headers confirm byte-range downloads are supported. */
    public static boolean supportsByteRanges(int httpCode, String acceptRangesHeader, String contentRangeHeader) {
        if (httpCode == 206) {
            return true;
        }
        if (acceptRangesHeader != null && acceptRangesHeader.toLowerCase(Locale.US).contains("bytes")) {
            return true;
        }
        return contentRangeHeader != null
                && contentRangeHeader.toLowerCase(Locale.US).startsWith("bytes ")
                && parseContentRangeTotal(contentRangeHeader, 0L, -1L) > 0L;
    }

    /** Computes download percentage [0..100], or -1 when totalBytes is unknown. */
    public static int computePercent(long downloadedBytes, long totalBytes) {
        if (totalBytes <= 0L) return -1;
        long clamped = Math.max(0L, Math.min(downloadedBytes, totalBytes));
        return (int) Math.min(100L, (clamped * 100L) / totalBytes);
    }

    /** Formats human-readable downloaded/total size with percentage, e.g. "48.2 / 216.0 МБ · 22%". */
    public static String formatSizeAndPercent(long downloadedBytes, long totalBytes) {
        long safeDone = Math.max(0L, downloadedBytes);
        final double kb = 1024.0;
        final double mb = 1024.0 * 1024.0;
        final double gb = 1024.0 * 1024.0 * 1024.0;
        if (totalBytes <= 0L) {
            if (safeDone >= 1024L * 1024L) {
                return String.format(Locale.US, "%.1f МБ", safeDone / mb);
            }
            if (safeDone >= 1024L) {
                return String.format(Locale.US, "%.0f КБ", safeDone / kb);
            }
            return safeDone + " Б";
        }
        long clamped = Math.min(safeDone, totalBytes);
        int pct = computePercent(clamped, totalBytes);
        if (totalBytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.2f / %.2f ГБ · %d%%", clamped / gb, totalBytes / gb, pct);
        }
        if (totalBytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f / %.1f МБ · %d%%", clamped / mb, totalBytes / mb, pct);
        }
        return String.format(Locale.US, "%.1f / %.1f КБ · %d%%", clamped / kb, totalBytes / kb, pct);
    }

    /** Formats transfer speed in Russian units, e.g. "11.4 МБ/с". */
    public static String formatSpeed(long bytesPerSec) {
        if (bytesPerSec <= 0L) return "";
        if (bytesPerSec >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f МБ/с", bytesPerSec / (1024.0 * 1024.0));
        }
        if (bytesPerSec >= 1024L) {
            return String.format(Locale.US, "%.0f КБ/с", bytesPerSec / 1024.0);
        }
        return bytesPerSec + " Б/с";
    }

    /** Formats remaining time estimate in Russian, e.g. "~15 сек" or "~2 мин 10 сек". */
    public static String formatEta(long remainingBytes, long bytesPerSec) {
        if (remainingBytes <= 0L || bytesPerSec <= 0L) return "";
        long secs = Math.max(1L, (remainingBytes + bytesPerSec - 1L) / bytesPerSec);
        if (secs < 60L) {
            return "~" + secs + " сек";
        }
        long mins = secs / 60L;
        long remSecs = secs % 60L;
        if (mins < 60L) {
            return remSecs > 0L ? ("~" + mins + " мин " + remSecs + " сек") : ("~" + mins + " мин");
        }
        long hours = mins / 60L;
        long remMins = mins % 60L;
        return remMins > 0L ? ("~" + hours + " ч " + remMins + " мин") : ("~" + hours + " ч");
    }

    /** Formats secondary live speed + ETA line, e.g. "11.4 МБ/с · ~15 сек". */
    public static String formatSpeedAndEta(long downloadedBytes, long totalBytes, long bytesPerSec) {
        String speed = formatSpeed(bytesPerSec);
        if (speed.isEmpty()) return "";
        if (totalBytes <= 0L) return speed;
        long remaining = Math.max(0L, totalBytes - Math.max(0L, downloadedBytes));
        String eta = formatEta(remaining, bytesPerSec);
        return eta.isEmpty() ? speed : (speed + " · " + eta);
    }

    /** Formats compact live download progress: "48.2 / 216.0 МБ · 22% · 11.4 МБ/с". */
    public static String formatDownloadProgress(long downloadedBytes, long totalBytes, long bytesPerSec) {
        String sizePart = formatSizeAndPercent(downloadedBytes, totalBytes);
        String speed = formatSpeed(bytesPerSec);
        return speed.isEmpty() ? sizePart : (sizePart + " · " + speed);
    }

    /** Formats full single-line notification progress including ETA: "48.2 / 216.0 МБ · 22% · 11.4 МБ/с · ~15 сек". */
    public static String formatDownloadProgressWithEta(long downloadedBytes, long totalBytes, long bytesPerSec) {
        String sizePart = formatSizeAndPercent(downloadedBytes, totalBytes);
        String speedEta = formatSpeedAndEta(downloadedBytes, totalBytes, bytesPerSec);
        return speedEta.isEmpty() ? sizePart : (sizePart + " · " + speedEta);
    }

    /** Extracts CI/build number from tags like v12.10.6-ci282, 12.10.6-colgram.ci282, or "Colgram 12.10.6 (Build 282)". */
    public static int extractBuildNumber(String tag) {
        return extractTrailingBuildNumber(tag);
    }

    private static int extractTrailingBuildNumber(String tag) {
        if (tag == null) return -1;
        String trimmed = tag.trim();
        if (trimmed.isEmpty() || LOCAL_STAMP_PATTERN.matcher(trimmed).find()) {
            return -1;
        }
        if (LOCAL_SUFFIX_PATTERN.matcher(trimmed).find()) {
            return 0;
        }
        Matcher ciMatcher = CI_BUILD_PATTERN.matcher(trimmed);
        if (ciMatcher.find()) {
            return parsePositiveIntBounded(ciMatcher.group(1));
        }
        Matcher buildWord = BUILD_WORD_PATTERN.matcher(trimmed);
        if (buildWord.find()) {
            return parsePositiveIntBounded(buildWord.group(1));
        }
        Matcher m = TRAILING_BUILD_PATTERN.matcher(trimmed);
        if (m.find()) {
            return parsePositiveIntBounded(m.group(1));
        }
        return DOTTED_VERSION_PATTERN.matcher(trimmed).find() ? 0 : -1;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}

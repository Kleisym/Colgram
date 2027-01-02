package org.colgram.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;

/**
 * Keyless, parallel multi-source live internet search, instant live market/math resolver,
 * and readable webpage extractor for grounded RAG.
 */
public final class ColgramAiWebSearch {

    public static final class SearchHit {
        public final String title;
        public final String url;
        public final String snippet;
        public final String source;
        public String pageExcerpt;

        public SearchHit(String title, String url, String snippet, String source) {
            this.title = title == null ? "" : title.trim();
            this.url = url == null ? "" : url.trim();
            this.snippet = snippet == null ? "" : snippet.trim();
            this.source = source == null ? "" : source.trim();
            this.pageExcerpt = "";
        }
    }

    private static final Pattern DDG_RESULT_CONTAINER = Pattern.compile(
            "(?is)<div[^>]*class=\"[^\"]*\\bresult\\b(?!s\\b)[^\"]*\"[^>]*>([\\s\\S]*?)(?=<div[^>]*class=\"[^\"]*\\bresult\\b(?!s\\b)[^\"]*\"[^>]*>|$)");
    private static final Pattern DDG_RESULT_ANCHOR = Pattern.compile(
            "(?is)<a[^>]*class=\"[^\"]*\\bresult__a\\b[^\"]*\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>");
    private static final Pattern DDG_RESULT_SNIPPET = Pattern.compile(
            "(?is)<(?:a|div)[^>]*class=\"[^\"]*\\bresult__snippet\\b[^\"]*\"[^>]*>(.*?)</(?:a|div)>");
    private static final Pattern DDG_LITE_LINK_CLS_FIRST = Pattern.compile(
            "<a[^>]*class=['\"]result-link['\"][^>]*href=['\"]([^'\"]+)['\"][^>]*>(.*?)</a>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DDG_LITE_LINK_HREF_FIRST = Pattern.compile(
            "<a[^>]*href=['\"]([^'\"]+)['\"][^>]*class=['\"]result-link['\"][^>]*>(.*?)</a>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG_STRIP = Pattern.compile("<[^>]+>");
    private static final Pattern SCRIPT_STYLE_STRIP = Pattern.compile(
            "(?is)<(?:script|style|noscript|svg|header|footer|nav|aside|form)[^>]*>.*?</(?:script|style|noscript|svg|header|footer|nav|aside|form)>");
    private static final Pattern PARAGRAPH_SPLIT = Pattern.compile(
            "(?is)<(?:p|li|h1|h2|h3|blockquote|article|td)[^>]*>(.*?)</(?:p|li|h1|h2|h3|blockquote|article|td)>");
    private static final Pattern BING_RSS_ITEM = Pattern.compile("(?is)<item>(.*?)</item>");
    private static final Pattern XML_TITLE = Pattern.compile("(?is)<title>(.*?)</title>");
    private static final Pattern XML_LINK = Pattern.compile("(?is)<link>(.*?)</link>");
    private static final Pattern XML_DESC = Pattern.compile("(?is)<description>(.*?)</description>");
    private static final Pattern JSON_PAGE_TITLE = Pattern.compile("\"title\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern JSON_PAGE_EXTRACT = Pattern.compile("\"extract\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern JSON_PAGE_FULLURL = Pattern.compile("\"fullurl\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern JSON_PAGES_OBJ = Pattern.compile("\"pages\"\\s*:\\s*\\{");
    private static final Pattern JSON_HITS_ARR = Pattern.compile("\"hits\"\\s*:\\s*\\[");
    private static final Pattern JSON_URL_FIELD = Pattern.compile("\"url\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern WIKI_ITEM_TITLE = Pattern.compile(
            "\"title\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"[\\s\\S]*?\"snippet\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern JSON_KV_ABSTRACT = Pattern.compile("\"AbstractText\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern JSON_KV_ABSTRACT_URL = Pattern.compile("\"AbstractURL\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern JSON_KV_HEADING = Pattern.compile("\"Heading\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern JSON_KV_RELATED = Pattern.compile("\"FirstURL\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"[\\s\\S]*?\"Text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern JSON_KV_RELATED_REV = Pattern.compile("\"Text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"[\\s\\S]*?\"FirstURL\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Pattern MATH_EXTRACT = Pattern.compile("^[\\s()0-9.,+\\-*/^]+$");

    private static final int MAX_HTML_BYTES = 262_144;
    private static final int SEARCH_CONNECT_TIMEOUT_MS = 2200;
    private static final int SEARCH_READ_TIMEOUT_MS = 2800;
    private static final int MAX_SEARCH_CACHE_ENTRIES = 64;
    private static final int MAX_RAW_CACHE_ENTRIES = 24;
    private static final long CACHE_TTL_FINANCE_MS = 5L * 60_000L;
    private static final long CACHE_TTL_NEWS_MS = 10L * 60_000L;
    private static final long CACHE_TTL_SEARCH_MS = 30L * 60_000L;

    private static final class CacheEntry<T> {
        final T value;
        final long expiresAtMs;

        CacheEntry(T value, long expiresAtMs) {
            this.value = value;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final class SearchCtx {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final Set<HttpURLConnection> activeConns =
                Collections.newSetFromMap(new ConcurrentHashMap<>());

        void cancelAll() {
            cancelled.set(true);
            for (HttpURLConnection conn : activeConns) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {}
            }
            activeConns.clear();
        }
    }

    private static final Object CACHE_LOCK = new Object();
    private static final LinkedHashMap<String, CacheEntry<List<SearchHit>>> SEARCH_CACHE =
            new LinkedHashMap<String, CacheEntry<List<SearchHit>>>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CacheEntry<List<SearchHit>>> eldest) {
                    return size() > MAX_SEARCH_CACHE_ENTRIES;
                }
            };
    private static final LinkedHashMap<String, CacheEntry<String>> RAW_CACHE =
            new LinkedHashMap<String, CacheEntry<String>>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CacheEntry<String>> eldest) {
                    return size() > MAX_RAW_CACHE_ENTRIES;
                }
            };

    private static final ExecutorService SEARCH_POOL = createSearchPool();

    private static ExecutorService createSearchPool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                4,
                4,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "colgram-ai-search");
                    t.setDaemon(true);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static List<SearchHit> copyHits(List<SearchHit> src) {
        List<SearchHit> out = new ArrayList<>(src.size());
        for (SearchHit h : src) {
            if (h == null) continue;
            SearchHit c = new SearchHit(h.title, h.url, h.snippet, h.source);
            c.pageExcerpt = h.pageExcerpt;
            out.add(c);
        }
        return out;
    }

    private static List<SearchHit> getCachedSearch(String key) {
        long now = System.currentTimeMillis();
        synchronized (CACHE_LOCK) {
            CacheEntry<List<SearchHit>> e = SEARCH_CACHE.get(key);
            if (e == null) return null;
            if (now >= e.expiresAtMs) {
                SEARCH_CACHE.remove(key);
                return null;
            }
            return copyHits(e.value);
        }
    }

    private static void putCachedSearch(String key, List<SearchHit> hits, long ttlMs) {
        if (hits == null || hits.isEmpty() || ttlMs <= 0L) return;
        synchronized (CACHE_LOCK) {
            SEARCH_CACHE.put(key, new CacheEntry<>(copyHits(hits), System.currentTimeMillis() + ttlMs));
        }
    }

    private ColgramAiWebSearch() {}

    public static List<SearchHit> search(String rawQuery, int maxResults, boolean fetchTopPages) {
        String query = cleanSearchQuery(rawQuery);
        if (query.isEmpty()) {
            return Collections.emptyList();
        }
        int limit = Math.max(1, Math.min(8, maxResults));
        boolean isFinance = looksLikeFinanceQuery(rawQuery) || looksLikeFinanceQuery(query);
        boolean isWeather = looksLikeWeatherQuery(rawQuery) || looksLikeWeatherQuery(query);
        boolean isNews = looksLikeNewsQuery(query);
        String cacheKey = ((isFinance || isWeather) ? rawQuery.trim() : query).toLowerCase(Locale.ROOT)
                + "|" + limit + "|" + (fetchTopPages ? 1 : 0);
        List<SearchHit> cached = getCachedSearch(cacheKey);
        if (cached != null) {
            return cached;
        }

        Map<String, SearchHit> merged = new LinkedHashMap<>();
        boolean cyrillic = containsCyrillic(query);

        // 0. Instant deterministic calculations & live market/weather feeds when applicable.
        SearchHit mathHit = tryEvalMathAsHit(rawQuery);
        if (mathHit != null) {
            merged.put(mathHit.url, mathHit);
        }

        // Fast-path: live structured Weather via Open-Meteo (geocoding + forecast, keyless!).
        if (isWeather) {
            final SearchCtx weatherCtx = new SearchCtx();
            List<SearchHit> liveWeather = Collections.emptyList();
            try {
                Future<List<SearchHit>> wf = SEARCH_POOL.submit(() -> fetchLiveWeatherHits(rawQuery, weatherCtx));
                liveWeather = wf.get(4200L, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
            } finally {
                weatherCtx.cancelAll();
            }
            if (liveWeather != null && !liveWeather.isEmpty()) {
                addAllUnique(merged, liveWeather);
                List<SearchHit> fastOut = new ArrayList<>(merged.values());
                if (fastOut.size() > limit) fastOut = new ArrayList<>(fastOut.subList(0, limit));
                putCachedSearch(cacheKey, fastOut, CACHE_TTL_NEWS_MS);
                return fastOut;
            }
        }

        // Fast-path: for currency / crypto conversion queries, fetch ONLY live structured market/FX APIs
        // (CoinGecko -> Binance -> OKX, open.er-api -> CBR -> Frankfurter) — zero noisy SEO pages!
        if (isFinance) {
            final SearchCtx finCtx = new SearchCtx();
            List<SearchHit> liveFin = Collections.emptyList();
            try {
                Future<List<SearchHit>> ff = SEARCH_POOL.submit(() -> fetchLiveFinanceHits(rawQuery, finCtx));
                liveFin = ff.get(4500L, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
            } finally {
                finCtx.cancelAll();
            }
            if (liveFin != null && !liveFin.isEmpty()) {
                addAllUnique(merged, liveFin);
                List<SearchHit> fastOut = new ArrayList<>(merged.values());
                if (fastOut.size() > limit) {
                    fastOut = new ArrayList<>(fastOut.subList(0, limit));
                }
                putCachedSearch(cacheKey, fastOut, CACHE_TTL_FINANCE_MS);
                return fastOut;
            }
        }

        // Launch live web engines in parallel with bounded timeout so offline/blocked providers never stall UX.
        final SearchCtx engineCtx = new SearchCtx();
        List<Callable<List<SearchHit>>> tasks = new ArrayList<>();
        if (isNews) {
            tasks.add(() -> fetchLiveNewsHits(query, cyrillic, limit, engineCtx));
        }
        tasks.add(() -> {
            String bingLocale = cyrillic ? "&setlang=ru&cc=ru" : "&setlang=en&cc=us";
            String rss = fetchText("https://www.bing.com/search?q=" + urlEncode(query) + "&format=rss" + bingLocale, engineCtx);
            return parseBingRssXml(rss, limit);
        });
        tasks.add(() -> {
            String wikiHost = cyrillic ? "ru.wikipedia.org" : "en.wikipedia.org";
            String wikiRichUrl = "https://" + wikiHost + "/w/api.php?action=query&generator=search&gsrsearch="
                    + urlEncode(query) + "&gsrlimit=" + Math.min(4, limit)
                    + "&prop=extracts|info&inprop=url&exintro=1&explaintext=1&exchars=750&format=json&utf8=1";
            List<SearchHit> wiki = parseWikipediaGeneratorJson(fetchText(wikiRichUrl, engineCtx), wikiHost, limit);
            if (wiki.isEmpty() && !engineCtx.cancelled.get()) {
                String wikiUrl = "https://" + wikiHost + "/w/api.php?action=query&list=search&srsearch="
                        + urlEncode(query) + "&utf8=1&format=json&srlimit=" + Math.min(4, limit);
                wiki = parseWikipediaJson(fetchText(wikiUrl, engineCtx), wikiHost, limit);
            }
            if (wiki.isEmpty() && cyrillic && !engineCtx.cancelled.get()) {
                String enRichUrl = "https://en.wikipedia.org/w/api.php?action=query&generator=search&gsrsearch="
                        + urlEncode(query) + "&gsrlimit=2&prop=extracts|info&inprop=url&exintro=1&explaintext=1&exchars=600&format=json&utf8=1";
                wiki = parseWikipediaGeneratorJson(fetchText(enRichUrl, engineCtx), "en.wikipedia.org", 2);
            }
            return wiki;
        });
        tasks.add(() -> {
            String iaUrl = "https://api.duckduckgo.com/?q=" + urlEncode(query)
                    + "&format=json&no_html=1&skip_disambig=1";
            List<SearchHit> ia = parseDuckDuckGoInstantJson(fetchText(iaUrl, engineCtx), limit);
            if (ia.isEmpty() && !engineCtx.cancelled.get()) {
                String ddgHtml = fetchText("https://html.duckduckgo.com/html/?q=" + urlEncode(query), engineCtx);
                ia = parseDuckDuckGoHtml(ddgHtml, limit);
                if (ia.isEmpty() && !engineCtx.cancelled.get()) {
                    ia = parseDuckDuckGoLite(fetchText("https://lite.duckduckgo.com/lite/?q=" + urlEncode(query), engineCtx), limit);
                }
            }
            return ia;
        });
        if (!cyrillic || query.toLowerCase(Locale.ROOT).matches(".*(ai|llm|python|java|rust|git|api|linux|qwen|deepseek|docker|code).*")) {
            tasks.add(() -> parseHnAlgoliaJson(
                    fetchText("https://hn.algolia.com/api/v1/search?query=" + urlEncode(query) + "&hitsPerPage=3", engineCtx),
                    limit));
        }

        // Race top search providers via CompletionService: return early once 2 good sources arrive or 1.8s elapses!
        java.util.concurrent.CompletionService<List<SearchHit>> ecs =
                new java.util.concurrent.ExecutorCompletionService<>(SEARCH_POOL);
        List<Future<List<SearchHit>>> submitted = new ArrayList<>(tasks.size());
        for (Callable<List<SearchHit>> task : tasks) {
            submitted.add(ecs.submit(task));
        }
        try {
            long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1800L);
            int goodSources = 0;
            int completed = 0;
            while (completed < submitted.size()) {
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0L) break;
                Future<List<SearchHit>> f = ecs.poll(remNs, TimeUnit.NANOSECONDS);
                if (f == null) break;
                completed++;
                try {
                    List<SearchHit> partial = f.get();
                    if (partial != null && !partial.isEmpty()) {
                        int beforeSz = merged.size();
                        addAllUnique(merged, partial);
                        if (merged.size() > beforeSz) {
                            goodSources++;
                            if (goodSources >= 2 && merged.size() >= 2) {
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
        } finally {
            engineCtx.cancelAll();
            for (Future<List<SearchHit>> f : submitted) {
                if (!f.isDone()) f.cancel(true);
            }
        }

        List<SearchHit> filtered = filterAndRankHits(new ArrayList<>(merged.values()), query, rawQuery);
        List<SearchHit> out = filtered;
        if (out.size() > limit) {
            out = new ArrayList<>(out.subList(0, limit));
        }

        // Parallel full-article reading of top external hits (up to 3) to eliminate truncated snippets.
        if (fetchTopPages && !out.isEmpty()) {
            final SearchCtx pageCtx = new SearchCtx();
            List<Callable<Void>> pageTasks = new ArrayList<>();
            int pagesToRead = Math.min(3, out.size());
            for (int i = 0; i < pagesToRead; i++) {
                final SearchHit hit = out.get(i);
                if (!"Live Market".equals(hit.source)
                        && !"Live FX".equals(hit.source)
                        && !"Live News".equals(hit.source)
                        && !"Live Weather".equals(hit.source)
                        && !"Instant Math".equals(hit.source)
                        && !"Calculator".equals(hit.source)
                        && hit.url.startsWith("http")
                        && hit.pageExcerpt.length() < 300) {
                    pageTasks.add(() -> {
                        String html = fetchText(hit.url, pageCtx);
                        if (!html.isEmpty()) {
                            String cleaned = extractCleanPageText(html, 2200);
                            if (cleaned.length() > hit.pageExcerpt.length()) {
                                hit.pageExcerpt = cleaned;
                            }
                        }
                        return null;
                    });
                }
            }
            if (!pageTasks.isEmpty()) {
                try {
                    SEARCH_POOL.invokeAll(pageTasks, 1800L, TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                } finally {
                    pageCtx.cancelAll();
                }
            }
        }
        if (!out.isEmpty()) {
            putCachedSearch(cacheKey, out, isNews ? CACHE_TTL_NEWS_MS : CACHE_TTL_SEARCH_MS);
        }
        return out;
    }

    private static final Pattern CLEAN_QUERY_PREFIX = Pattern.compile(
            "(?iu)^(?:привет|ку|хай|здаров|колити|koliti|пожалуйста|плиз|подскажи|скажи|дай|покажи|напиши|назови|проверь|найди в интернете|найди в сети|найди в гугле|найди|поищи|загугли|посмотри в инете|посмотри|узнай в инете|узнай|мне|актуальный|актуальная|актуальное|актуальную|текущий|текущая|текущее|свежий|свежая|свежие|что такое|кто такой|кто такая|расскажи про|расскажи о|объясни|какой сегодня|какая сегодня|какой сейчас|какой|какая|сколько сейчас стоит|сколько стоит|поч[её]м|search|find|lookup|tell me|give me|show me|what is|who is|current|latest)[,!?:\\s]+");

    public static String cleanSearchQuery(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\n', ' ').replace('\r', ' ').trim();
        for (int pass = 0; pass < 6; pass++) {
            String next = CLEAN_QUERY_PREFIX.matcher(s).replaceFirst("").trim();
            if (next.equals(s)) break;
            s = next;
        }
        s = s.replaceFirst("(?iu)\\s+(?:и напиши ответ.*|и вставь в ввод.*|и ответь в чат.*)$", "");
        s = s.replaceAll("[?!]+$", "").trim();
        if (s.length() > 160) {
            s = s.substring(0, 160).trim();
        }
        return s.trim();
    }

    public static String tryEvalMath(String raw) {
        if (raw == null) return null;
        String norm = raw.trim()
                .replaceAll("(?iu)(?:сколько будет|посчитай|вычисли|реши|calculate|compute|eval)\\s*", "")
                .replace(',', '.')
                .replace('х', '*')
                .replace('×', '*')
                .replace('÷', '/')
                .replace('?', ' ')
                .replace('=', ' ')
                .trim();
        if (norm.length() < 3 || norm.length() > 64 || !MATH_EXTRACT.matcher(norm).matches()) {
            return null;
        }
        boolean hasOp = norm.contains("+") || norm.contains("-") || norm.contains("*") || norm.contains("/") || norm.contains("^");
        if (!hasOp) return null;
        try {
            double val = new ExprParser(norm).parse();
            if (Double.isNaN(val) || Double.isInfinite(val)) return null;
            if (Math.abs(val - Math.rint(val)) < 1e-9 && Math.abs(val) < 1e15) {
                return Long.toString(Math.round(val));
            }
            return String.format(Locale.US, "%.4f", val).replaceAll("0+$", "").replaceAll("\\.$", "");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static SearchHit tryEvalMathAsHit(String raw) {
        String ans = tryEvalMath(raw);
        if (ans == null) return null;
        SearchHit hit = new SearchHit("Точный расчёт", "calc://colgram-math", raw.trim() + " = " + ans, "Calculator");
        hit.pageExcerpt = "Результат вычисления: " + ans;
        return hit;
    }

    private static boolean looksLikeNewsQuery(String q) {
        String l = q.toLowerCase(Locale.ROOT);
        return l.contains("новост") || l.contains("событи") || l.contains("произошло")
                || l.contains("главные темы") || l.contains("что нового в мире")
                || l.contains("it ") || l.contains(" ит ") || l.contains("news") || l.contains("headlines");
    }

    private static List<SearchHit> fetchLiveNewsHits(String query, boolean cyrillic, int limit, SearchCtx ctx) {
        List<SearchHit> out = new ArrayList<>();
        String l = query.toLowerCase(Locale.ROOT);
        // Topic-aware Google News RSS search first when user asks about a specific topic!
        String topic = query.replaceAll("(?iu)(?:^|\\s)(?:главные|последние|свежие|актуальные|сегодня|сегодняшние|новости|новость|про|о|об|в мире|за сегодня|news|headlines|today|latest|about)(?:\\s|$)", " ")
                .replaceAll("\\s+", " ").trim();
        if (topic.length() >= 2) {
            String topicUrl = cyrillic
                    ? "https://news.google.com/rss/search?q=" + urlEncode(topic) + "&hl=ru&gl=RU&ceid=RU:ru"
                    : "https://news.google.com/rss/search?q=" + urlEncode(topic) + "&hl=en-US&gl=US&ceid=US:en";
            out.addAll(parseNewsRssXml(fetchTextWithTtl(topicUrl, ctx, CACHE_TTL_NEWS_MS), "Google News", limit));
        }
        boolean wantsIt = l.contains("it") || l.contains("ит") || l.contains("технолог") || l.contains("ии") || l.contains("ai");
        if (wantsIt && out.size() < limit) {
            String habr = fetchTextWithTtl("https://habr.com/ru/rss/news/?fl=ru", ctx, CACHE_TTL_NEWS_MS);
            out.addAll(parseNewsRssXml(habr, "Habr", Math.min(3, limit - out.size())));
        }
        if (out.size() < limit) {
            String gnewsUrl = cyrillic
                    ? "https://news.google.com/rss?hl=ru&gl=RU&ceid=RU:ru"
                    : "https://news.google.com/rss?hl=en-US&gl=US&ceid=US:en";
            String gnews = fetchTextWithTtl(gnewsUrl, ctx, CACHE_TTL_NEWS_MS);
            out.addAll(parseNewsRssXml(gnews, "Google News", Math.max(2, limit - out.size())));
        }
        if (out.size() > limit) {
            return new ArrayList<>(out.subList(0, limit));
        }
        return out;
    }

    public static List<SearchHit> parseNewsRssXml(String xml, String providerLabel, int limit) {
        List<SearchHit> results = new ArrayList<>();
        if (xml == null || xml.isEmpty()) return results;
        Matcher itemM = BING_RSS_ITEM.matcher(xml);
        while (itemM.find() && results.size() < limit) {
            String block = itemM.group(1);
            String title = cleanHtmlText(extractTag(XML_TITLE, block));
            String url = unescapeHtml(extractTag(XML_LINK, block)).trim();
            String desc = cleanHtmlText(extractTag(XML_DESC, block));
            if (title.isEmpty() || title.length() < 14 || isBoilerplateNoise(title)) continue;
            if (desc.equalsIgnoreCase(title) || isBoilerplateNoise(desc)) {
                desc = "";
            }
            SearchHit hit = new SearchHit(title, url, desc, "Live News");
            hit.pageExcerpt = desc.isEmpty() ? title : (title + " — " + desc);
            results.add(hit);
        }
        return results;
    }

    private static final Pattern STRICT_CRYPTO_TOKEN = Pattern.compile(
            "(?iu)(?:^|[^a-zа-яё0-9_])(btc|bitcoin|биткоин\\p{L}*|биток|битка|битку|eth|ethereum|эфириум\\p{L}*|эфира|эфир(?!\\s+(?:в|на|прям))|toncoin|тонкоин\\p{L}*|usdt|юсдт|тезер\\p{L}*|sol|solana|солан\\p{L}*|notcoin|ноткоин\\p{L}*|dogs|догс|bnb|бнб|xrp|рипл\\p{L}*|doge|dogecoin|догкоин\\p{L}*|доги|trx|tron|трон\\p{L}*|ltc|litecoin|лайткоин\\p{L}*|ada|cardano|avax|polkadot|chainlink|shib|pepe|sui|apt|aptos|крипт\\p{L}*)(?:$|[^a-zа-яё0-9_])");
    private static final Pattern STRICT_FIAT_TOKEN = Pattern.compile(
            "(?iu)(?:^|[^a-zа-яё0-9_])(usd|eur|rub|cny|kzt|gbp|try|uah|byn|aed|доллар\\p{L}*|бакс\\p{L}*|евро|рубл\\p{L}*|руб|юан\\p{L}*|тенг\\p{L}*|фунт\\p{L}*|лир[аыуе]?|гривн\\p{L}*|дирхам\\p{L}*|валют\\p{L}*)(?:$|[^a-zа-яё0-9_])");
    private static final Pattern STRICT_TON_CRYPTO = Pattern.compile(
            "(?iu)(?:^|[^a-zа-яё0-9_])(ton|toncoin|тонкоин\\p{L}*|тон[ауе]?)(?:$|[^a-zа-яё0-9_])");
    private static final Pattern STRICT_COIN_CONTEXT = Pattern.compile(
            "(?iu)(?:^|[^a-zа-яё0-9_])(монет\\p{L}*|крипт\\p{L}*|коин\\p{L}*|токен\\p{L}*|курс\\p{L}*|цен[аыуе]|стоимост\\p{L}*|скок\\s+стоит|сколько\\s+стоит|поч[её]м|котировк\\p{L}*)(?:$|[^a-zа-яё0-9_])");
    private static final Pattern STRICT_MONEY_SIGN = Pattern.compile(
            "(?:\\$\\s*[0-9]|[0-9]\\s*\\$|€\\s*[0-9]|[0-9]\\s*€|₽\\s*[0-9]|[0-9]\\s*₽)");
    private static final Pattern STRICT_RATE_WORD = Pattern.compile(
            "(?iu)(?:^|[^a-zа-яё0-9_])(курс[ауеы]?|обменн\\p{L}*|котировк\\p{L}*|цб\\s*рф|сколько\\s+стоит|скок\\s+стоит|поч[её]м|цен[аыуе]\\s+на|переведи\\s+[0-9]|конверт\\p{L}*)(?:$|[^a-zа-яё0-9_])");
    private static final Pattern NON_FINANCE_COURSE_PHRASE = Pattern.compile(
            "(?iu)(?:в\\s+курсе|курс[аеу]?\\s+(?:обучен|програм|лекц|молод|python|java|истор|математ|англ|дизайн|лечен|антибиотик)|(?:перв|втор|трет|четверт|пят)\\p{L}*\\s+курс|прям\\p{L}*\\s+эфир)");
    private static final Pattern NON_CRYPTO_TON_PHRASE = Pattern.compile(
            "(?iu)(?:тон\\s+(?:кожи|лица|голоса|речи|разговор|сообщени)|смени\\s+тон|хорош\\p{L}*\\s+тон|плох\\p{L}*\\s+тон|в\\s+тон)");
    private static final Pattern WEATHER_QUERY_PAT = Pattern.compile(
            "(?iu)(?:^|[^a-zа-яё0-9_])(погод\\p{L}*|прогноз\\s+погод\\p{L}*|температур\\p{L}*\\s+в|weather|forecast)(?:$|[^a-zа-яё0-9_])");

    private static final String[][] COIN_CATALOG = {
            {"the-open-network", "TON", "Toncoin", "тонкоин|toncoin|ton"},
            {"bitcoin", "BTC", "Bitcoin", "биткоин|биток|битка|битку|bitcoin|btc"},
            {"ethereum", "ETH", "Ethereum", "эфириум|эфира|эфир|ethereum|eth"},
            {"tether", "USDT", "Tether", "юсдт|тезер|tether|usdt"},
            {"solana", "SOL", "Solana", "солан|solana|sol"},
            {"notcoin", "NOT", "Notcoin", "ноткоин|notcoin|not"},
            {"dogs-2", "DOGS", "DOGS", "догс|dogs"},
            {"binancecoin", "BNB", "BNB", "бнб|binancecoin|bnb"},
            {"ripple", "XRP", "XRP", "рипл|ripple|xrp"},
            {"dogecoin", "DOGE", "Dogecoin", "догкоин|доги|dogecoin|doge"},
            {"tron", "TRX", "TRON", "трон|tron|trx"},
            {"litecoin", "LTC", "Litecoin", "лайткоин|litecoin|ltc"},
            {"cardano", "ADA", "Cardano", "cardano|ada"},
            {"avalanche-2", "AVAX", "Avalanche", "avalanche|avax"},
            {"polkadot", "DOT", "Polkadot", "polkadot|dot"},
            {"chainlink", "LINK", "Chainlink", "chainlink|link"},
            {"shiba-inu", "SHIB", "Shiba Inu", "shiba|shib"},
            {"pepe", "PEPE", "Pepe", "pepe"},
            {"sui", "SUI", "Sui", "sui"},
            {"aptos", "APT", "Aptos", "aptos|apt"},
    };

    public static boolean looksLikeWeatherQuery(String q) {
        if (q == null || q.trim().isEmpty()) return false;
        return WEATHER_QUERY_PAT.matcher(q.trim()).find();
    }

    public static boolean looksLikeFinanceQuery(String q) {
        if (q == null || q.trim().isEmpty()) return false;
        String s = q.trim();
        String ls = s.toLowerCase(Locale.ROOT);
        if ((ls.contains("прямой эфир") || ls.contains("прямом эфире") || ls.contains("в эфире"))
                && !STRICT_RATE_WORD.matcher(s).find()
                && !STRICT_COIN_CONTEXT.matcher(s).find()
                && !STRICT_FIAT_TOKEN.matcher(s).find()
                && !STRICT_MONEY_SIGN.matcher(s).find()) {
            return false;
        }
        if (NON_FINANCE_COURSE_PHRASE.matcher(s).find()
                && !STRICT_CRYPTO_TOKEN.matcher(s).find()
                && !STRICT_FIAT_TOKEN.matcher(s).find()
                && !STRICT_MONEY_SIGN.matcher(s).find()) {
            return false;
        }
        boolean hasCrypto = STRICT_CRYPTO_TOKEN.matcher(s).find();
        boolean hasFiat = STRICT_FIAT_TOKEN.matcher(s).find();
        boolean hasMoneySign = STRICT_MONEY_SIGN.matcher(s).find();
        boolean hasRateWord = STRICT_RATE_WORD.matcher(s).find();
        boolean hasCoinCtx = STRICT_COIN_CONTEXT.matcher(s).find();
        boolean hasTonWord = STRICT_TON_CRYPTO.matcher(s).find() && !NON_CRYPTO_TON_PHRASE.matcher(s).find();
        if (hasTonWord && (hasRateWord || hasCoinCtx || hasFiat || hasCrypto || hasMoneySign)) {
            return true;
        }
        if (hasCrypto && (hasRateWord || hasCoinCtx || hasFiat || hasMoneySign || s.length() <= 32)) return true;
        if (hasFiat && (hasRateWord || hasMoneySign || extractQueryAmount(s) > 0)) return true;
        if (hasMoneySign && (hasRateWord || hasFiat || hasCrypto)) return true;
        return false;
    }

    private static List<String[]> matchRequestedCoins(String query) {
        List<String[]> matched = new ArrayList<>();
        if (query == null || query.trim().isEmpty()) return matched;
        String lq = query.toLowerCase(Locale.ROOT);
        boolean hasCoinCtx = STRICT_COIN_CONTEXT.matcher(query).find()
                || STRICT_FIAT_TOKEN.matcher(query).find()
                || STRICT_MONEY_SIGN.matcher(query).find()
                || STRICT_RATE_WORD.matcher(query).find();
        for (String[] coin : COIN_CATALOG) {
            String sym = coin[1];
            String patStr = "(?iu)(?:^|[^a-zа-яё0-9_])(?:" + coin[3] + ")(?:$|[^a-zа-яё0-9_])";
            if ("TON".equals(sym)) {
                if (STRICT_TON_CRYPTO.matcher(lq).find() && !NON_CRYPTO_TON_PHRASE.matcher(lq).find()) {
                    matched.add(coin);
                }
            } else if ("NOT".equals(sym)) {
                if (Pattern.compile("(?iu)(?:^|[^a-zа-яё0-9_])(?:notcoin|ноткоин\\p{L}*)(?:$|[^a-zа-яё0-9_])").matcher(lq).find()
                        || (hasCoinCtx && Pattern.compile("(?iu)(?:^|[^a-zа-яё0-9_])not(?:$|[^a-zа-яё0-9_])").matcher(lq).find())) {
                    matched.add(coin);
                }
            } else if ("LINK".equals(sym)) {
                if (Pattern.compile("(?iu)(?:^|[^a-zа-яё0-9_])(?:chainlink|чейнлинк\\p{L}*)(?:$|[^a-zа-яё0-9_])").matcher(lq).find()
                        || (hasCoinCtx && Pattern.compile("(?iu)(?:^|[^a-zа-яё0-9_])link(?:$|[^a-zа-яё0-9_])").matcher(lq).find())) {
                    matched.add(coin);
                }
            } else if ("DOT".equals(sym)) {
                if (Pattern.compile("(?iu)(?:^|[^a-zа-яё0-9_])(?:polkadot|полкадот\\p{L}*)(?:$|[^a-zа-яё0-9_])").matcher(lq).find()
                        || (hasCoinCtx && Pattern.compile("(?iu)(?:^|[^a-zа-яё0-9_])dot(?:$|[^a-zа-яё0-9_])").matcher(lq).find())) {
                    matched.add(coin);
                }
            } else if ("ETH".equals(sym)) {
                if (Pattern.compile(patStr).matcher(lq).find() && !lq.contains("прямой эфир") && !lq.contains("прямом эфире")) {
                    matched.add(coin);
                }
            } else if (Pattern.compile(patStr).matcher(lq).find()) {
                matched.add(coin);
            }
        }
        return matched;
    }

    private static List<SearchHit> fetchLiveFinanceHits(String query, SearchCtx ctx) {
        List<SearchHit> out = new ArrayList<>();
        if (query == null || query.trim().isEmpty()) return out;
        List<String[]> matchedCoins = matchRequestedCoins(query);
        boolean explicitFiat = STRICT_FIAT_TOKEN.matcher(query).find()
                || STRICT_MONEY_SIGN.matcher(query).find();
        boolean wantsCrypto = !matchedCoins.isEmpty()
                || STRICT_CRYPTO_TOKEN.matcher(query).find()
                || (STRICT_TON_CRYPTO.matcher(query).find() && looksLikeFinanceQuery(query));
        boolean wantsFiat = explicitFiat
                || query.toLowerCase(Locale.ROOT).contains("usdt")
                || wantsCrypto;

        // 1. Query CoinGecko FIRST when crypto is requested so FX hits never appear ahead of crypto
        //    and fiat-only hits are never returned when crypto providers fail.
        List<SearchHit> cryptoHits = new ArrayList<>();
        double usdRub = -1.0;
        if (wantsCrypto) {
            StringBuilder ids = new StringBuilder();
            if (!matchedCoins.isEmpty()) {
                for (int i = 0; i < matchedCoins.size(); i++) {
                    if (i > 0) ids.append(',');
                    ids.append(matchedCoins.get(i)[0]);
                }
            } else {
                ids.append("bitcoin,ethereum,the-open-network,tether");
            }
            String cg = fetchTextWithTtl(
                    "https://api.coingecko.com/api/v3/simple/price?ids=" + ids
                            + "&vs_currencies=usd,rub&include_24hr_change=true",
                    ctx,
                    CACHE_TTL_FINANCE_MS);
            cryptoHits.addAll(parseCoinGeckoPriceJson(cg, query));
            if (cryptoHits.isEmpty() && (ctx == null || !ctx.cancelled.get())) {
                // Only fetch USD/RUB for RUB conversion when falling back to USDT-denominated exchanges.
                String fxForConv = fetchTextWithTtl("https://open.er-api.com/v6/latest/USD", ctx, CACHE_TTL_FINANCE_MS);
                if (!fxForConv.isEmpty()) usdRub = parseDoubleSafe(extractJsonNumber(fxForConv, "RUB"));
                if (usdRub <= 0 && (ctx == null || !ctx.cancelled.get())) {
                    String cbrConv = fetchTextWithTtl("https://www.cbr-xml-daily.ru/daily_json.js", ctx, CACHE_TTL_FINANCE_MS);
                    if (!cbrConv.isEmpty()) usdRub = extractCbrRate(cbrConv, "USD");
                }
                List<String[]> targets = matchedCoins.isEmpty()
                        ? Collections.singletonList(COIN_CATALOG[0]) : matchedCoins;
                StringBuilder fb = new StringBuilder();
                String dateStamp = currentDateRu();
                String sourceUsed = "";
                for (String[] coin : targets) {
                    if (ctx != null && ctx.cancelled.get()) break;
                    String sym = coin[1];
                    if ("USDT".equals(sym)) {
                        if (fb.length() > 0) fb.append(' ');
                        fb.append("1 Tether (USDT) = $1.00");
                        if (usdRub > 0) fb.append(" (≈ ").append(formatAdaptivePrice(usdRub)).append(" ₽)");
                        fb.append('.');
                        continue;
                    }
                    String bn = fetchTextWithTtl("https://api.binance.com/api/v3/ticker/24hr?symbol=" + sym + "USDT", ctx, CACHE_TTL_FINANCE_MS);
                    SearchHit bnHit = parseBinanceTickerJson(bn, sym, coin[2], usdRub);
                    if (bnHit != null) {
                        if (fb.length() > 0) fb.append(' ');
                        fb.append(bnHit.snippet);
                        sourceUsed = "Binance";
                        continue;
                    }
                    String okx = fetchTextWithTtl("https://www.okx.com/api/v5/market/ticker?instId=" + sym + "-USDT", ctx, CACHE_TTL_FINANCE_MS);
                    SearchHit okxHit = parseOkxTickerJson(okx, sym, coin[2], usdRub);
                    if (okxHit != null) {
                        if (fb.length() > 0) fb.append(' ');
                        fb.append(okxHit.snippet);
                        sourceUsed = "OKX";
                    }
                }
                if (fb.length() > 0) {
                    String txt = fb.toString().trim() + " (актуально на " + dateStamp
                            + (sourceUsed.isEmpty() ? "" : ", " + sourceUsed) + ").";
                    SearchHit hit = new SearchHit("[Криптовалюта] Курс на " + dateStamp,
                            "https://www.binance.com/", txt, "Live Market");
                    hit.pageExcerpt = txt;
                    cryptoHits.add(hit);
                }
            }
            if (cryptoHits.isEmpty()) {
                // Never return fiat-only FX rates when a crypto lookup failed.
                return out;
            }
            out.addAll(cryptoHits);
        }

        if (wantsFiat && (!wantsCrypto || explicitFiat)) {
            String fx = fetchTextWithTtl("https://open.er-api.com/v6/latest/USD", ctx, CACHE_TTL_FINANCE_MS);
            List<SearchHit> fxHits = parseExchangeRateJson(fx, query);
            if (!fx.isEmpty() && usdRub <= 0) usdRub = parseDoubleSafe(extractJsonNumber(fx, "RUB"));
            if (fxHits.isEmpty() && (ctx == null || !ctx.cancelled.get())) {
                String cbr = fetchTextWithTtl("https://www.cbr-xml-daily.ru/daily_json.js", ctx, CACHE_TTL_FINANCE_MS);
                fxHits = parseCbrDailyJson(cbr, query);
                if (!cbr.isEmpty() && usdRub <= 0) {
                    usdRub = extractCbrRate(cbr, "USD");
                }
            }
            if (fxHits.isEmpty() && (ctx == null || !ctx.cancelled.get())) {
                String ff = fetchTextWithTtl("https://api.frankfurter.app/latest?from=USD&to=EUR,CNY,GBP,TRY", ctx, CACHE_TTL_FINANCE_MS);
                fxHits = parseExchangeRateJson(ff, query);
            }
            if (!wantsCrypto) {
                out.addAll(fxHits);
            }
        }
        return out;
    }

    public static SearchHit parseBinanceTickerJson(String json, String ticker, String coinName, double usdRub) {
        if (json == null || json.isEmpty()) return null;
        double price = parseDoubleSafe(extractJsonStringOrNumber(json, "lastPrice"));
        if (price <= 0 || !Double.isFinite(price)) return null;
        double chg = parseDoubleSafe(extractJsonStringOrNumber(json, "priceChangePercent"));
        StringBuilder sb = new StringBuilder();
        sb.append("1 ").append(coinName).append(" (").append(ticker).append(") = $").append(formatAdaptivePrice(price));
        if (usdRub > 0) {
            sb.append(" (≈ ").append(formatAdaptivePrice(price * usdRub)).append(" ₽)");
        }
        if (Double.isFinite(chg) && Math.abs(chg) < 1000.0) {
            sb.append(String.format(Locale.US, ", 24ч: %+.2f%%", chg));
        }
        sb.append('.');
        SearchHit h = new SearchHit("[Криптовалюта] " + coinName + " (" + ticker + ")", "https://www.binance.com/en/trade/" + ticker + "_USDT", sb.toString(), "Live Market");
        h.pageExcerpt = sb.toString();
        return h;
    }

    public static SearchHit parseOkxTickerJson(String json, String ticker, String coinName, double usdRub) {
        if (json == null || json.isEmpty()) return null;
        double last = parseDoubleSafe(extractJsonStringOrNumber(json, "last"));
        if (last <= 0 || !Double.isFinite(last)) return null;
        double open = parseDoubleSafe(extractJsonStringOrNumber(json, "open24h"));
        StringBuilder sb = new StringBuilder();
        sb.append("1 ").append(coinName).append(" (").append(ticker).append(") = $").append(formatAdaptivePrice(last));
        if (usdRub > 0) {
            sb.append(" (≈ ").append(formatAdaptivePrice(last * usdRub)).append(" ₽)");
        }
        if (open > 0) {
            double pct = ((last - open) / open) * 100.0;
            sb.append(String.format(Locale.US, ", 24ч: %+.2f%%", pct));
        }
        sb.append('.');
        SearchHit h = new SearchHit("[Криптовалюта] " + coinName + " (" + ticker + ")", "https://www.okx.com/trade-spot/" + ticker.toLowerCase(Locale.ROOT) + "-usdt", sb.toString(), "Live Market");
        h.pageExcerpt = sb.toString();
        return h;
    }

    private static double extractCbrRate(String json, String code) {
        if (json == null || json.isEmpty()) return -1.0;
        Matcher m = Pattern.compile("\"" + Pattern.quote(code) + "\"\\s*:\\s*\\{([^}]*)\\}").matcher(json);
        if (!m.find()) return -1.0;
        String body = m.group(1);
        double val = parseDoubleSafe(extractJsonNumber(body, "Value"));
        double nom = parseDoubleSafe(extractJsonNumber(body, "Nominal"));
        if (val <= 0) return -1.0;
        return (nom > 0) ? (val / nom) : val;
    }

    public static List<SearchHit> parseCbrDailyJson(String json, String query) {
        List<SearchHit> hits = new ArrayList<>();
        if (json == null || json.isEmpty()) return hits;
        double usd = extractCbrRate(json, "USD");
        double eur = extractCbrRate(json, "EUR");
        double cny = extractCbrRate(json, "CNY");
        double kzt = extractCbrRate(json, "KZT");
        double gbp = extractCbrRate(json, "GBP");
        double trl = extractCbrRate(json, "TRY");
        if (usd <= 0 && eur <= 0) return hits;
        String dateStamp = currentDateRu();
        StringBuilder sb = new StringBuilder();
        double amt = extractQueryAmount(query);
        String lq = query == null ? "" : query.toLowerCase(Locale.ROOT);
        if (amt > 0 && usd > 0) {
            boolean fromEur = lq.contains("евро") || lq.contains("eur") || lq.contains("€");
            if (fromEur && eur > 0) {
                sb.append(formatCompactNum(amt)).append(" EUR = ").append(formatAdaptivePrice(amt * eur)).append(" RUB. ");
            } else {
                sb.append(formatCompactNum(amt)).append(" USD = ").append(formatAdaptivePrice(amt * usd)).append(" RUB. ");
            }
        }
        if (usd > 0) sb.append("1 USD = ").append(formatMoney2(usd)).append(" RUB. ");
        if (eur > 0) sb.append("1 EUR = ").append(formatMoney2(eur)).append(" RUB. ");
        if (cny > 0) sb.append("1 CNY = ").append(formatMoney2(cny)).append(" RUB. ");
        if (gbp > 0) sb.append("1 GBP = ").append(formatMoney2(gbp)).append(" RUB. ");
        if (trl > 0) sb.append("1 TRY = ").append(formatMoney2(trl)).append(" RUB. ");
        if (kzt > 0) sb.append("1 KZT = ").append(formatAdaptivePrice(kzt)).append(" RUB. ");
        sb.append("Источник: ЦБ РФ (").append(dateStamp).append(").");
        String txt = sb.toString().trim();
        SearchHit h = new SearchHit("[Курс валют] ЦБ РФ (" + dateStamp + ")", "https://www.cbr.ru/", txt, "Live FX");
        h.pageExcerpt = txt;
        hits.add(h);
        return hits;
    }

    public static List<SearchHit> parseCoinGeckoPriceJson(String json, String query) {
        List<SearchHit> hits = new ArrayList<>();
        if (json == null || json.isEmpty()) return hits;
        String dateStamp = currentDateRu();
        StringBuilder sb = new StringBuilder();
        double amt = extractQueryAmount(query);
        List<String[]> matched = matchRequestedCoins(query);
        if (amt > 0) {
            String[] chosen = matched.isEmpty() ? null : matched.get(0);
            if (chosen != null) {
                String coinId = chosen[0];
                String ticker = chosen[1];
                double rubRate = extractCoinCurrencyRate(json, coinId, "rub");
                double usdRate = extractCoinCurrencyRate(json, coinId, "usd");
                String lq = query == null ? "" : query.toLowerCase(Locale.ROOT);
                if (rubRate > 0 && (lq.contains("руб") || lq.contains("rub") || lq.contains("₽"))) {
                    sb.append("Точный расчёт на ").append(dateStamp).append(": ")
                            .append(formatCompactNum(amt)).append(' ').append(ticker)
                            .append(" = ").append(formatAdaptivePrice(amt * rubRate)).append(" ₽ (1 ")
                            .append(chosen[2]).append(" (").append(ticker).append(") = ")
                            .append(formatAdaptivePrice(rubRate)).append(" ₽). ");
                } else if (usdRate > 0) {
                    sb.append("Точный расчёт на ").append(dateStamp).append(": ")
                            .append(formatCompactNum(amt)).append(' ').append(ticker)
                            .append(" = $").append(formatAdaptivePrice(amt * usdRate));
                    if (rubRate > 0) {
                        sb.append(" (≈ ").append(formatAdaptivePrice(amt * rubRate)).append(" ₽)");
                    }
                    sb.append(". ");
                }
            }
        }
        String[][] toShow = matched.isEmpty()
                ? new String[][]{COIN_CATALOG[1], COIN_CATALOG[2], COIN_CATALOG[0], COIN_CATALOG[3]}
                : matched.toArray(new String[0][]);
        for (String[] coin : toShow) {
            appendCoin(sb, json, coin[0], coin[1], coin[2]);
        }
        if (sb.length() == 0) {
            for (String[] coin : COIN_CATALOG) {
                appendCoin(sb, json, coin[0], coin[1], coin[2]);
            }
        }
        if (sb.length() > 0) {
            sb.append("Дата курса: ").append(dateStamp).append('.');
            String txt = sb.toString().trim();
            SearchHit hit = new SearchHit("[Криптовалюта] Курс на " + dateStamp, "https://www.coingecko.com/", txt, "Live Market");
            hit.pageExcerpt = txt;
            hits.add(hit);
        }
        return hits;
    }

    private static double extractCoinCurrencyRate(String json, String id, String cur) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(id) + "\"\\s*:\\s*\\{([^}]*)\\}").matcher(json);
        if (!m.find()) return -1.0;
        String num = extractJsonNumber(m.group(1), cur);
        if (num.isEmpty()) return -1.0;
        return parseDoubleSafe(num);
    }

    private static void appendCoin(StringBuilder sb, String json, String id, String ticker, String coinName) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(id) + "\"\\s*:\\s*\\{([^}]*)\\}").matcher(json);
        if (!m.find()) return;
        String body = m.group(1);
        double usdVal = parseDoubleSafe(extractJsonNumber(body, "usd"));
        double rubVal = parseDoubleSafe(extractJsonNumber(body, "rub"));
        double chgVal = parseDoubleSafe(extractJsonNumber(body, "usd_24h_change"));
        if (usdVal <= 0 && rubVal <= 0) return;
        sb.append("1 ").append(coinName).append(" (").append(ticker).append(") = ");
        if (usdVal > 0) sb.append('$').append(formatAdaptivePrice(usdVal));
        if (rubVal > 0) {
            if (usdVal > 0) sb.append(" (≈ ").append(formatAdaptivePrice(rubVal)).append(" ₽)");
            else sb.append(formatAdaptivePrice(rubVal)).append(" ₽");
        }
        if (Double.isFinite(chgVal) && chgVal > -100.0 && chgVal < 1000.0 && !extractJsonNumber(body, "usd_24h_change").isEmpty()) {
            sb.append(String.format(Locale.US, ", 24ч: %+.2f%%", chgVal));
        }
        sb.append(". ");
    }

    public static List<SearchHit> parseExchangeRateJson(String json, String query) {
        List<SearchHit> hits = new ArrayList<>();
        if (json == null || json.isEmpty()) return hits;
        String rubRaw = extractJsonNumber(json, "RUB");
        String eurRaw = extractJsonNumber(json, "EUR");
        String cnyRaw = extractJsonNumber(json, "CNY");
        String gbpRaw = extractJsonNumber(json, "GBP");
        String tryRaw = extractJsonNumber(json, "TRY");
        String kztRaw = extractJsonNumber(json, "KZT");
        if (rubRaw.isEmpty() && eurRaw.isEmpty() && cnyRaw.isEmpty() && gbpRaw.isEmpty() && tryRaw.isEmpty()) {
            return hits;
        }

        String dateStamp = extractFxDate(json);
        double usdRub = parseDoubleSafe(rubRaw);
        double usdEur = parseDoubleSafe(eurRaw);
        double usdCny = parseDoubleSafe(cnyRaw);
        double usdGbp = parseDoubleSafe(gbpRaw);
        double usdTry = parseDoubleSafe(tryRaw);
        double usdKzt = parseDoubleSafe(kztRaw);
        double eurRub = (usdRub > 0 && usdEur > 0) ? (usdRub / usdEur) : -1.0;

        boolean anyRate = false;
        StringBuilder sb = new StringBuilder();
        double amt = extractQueryAmount(query);
        String lq = query == null ? "" : query.toLowerCase(Locale.ROOT);
        if (amt > 0 && usdRub > 0) {
            boolean fromEur = lq.contains("евро") || lq.contains("eur") || lq.contains("€");
            boolean fromRub = (lq.contains("руб") || lq.contains("rub") || lq.contains("₽"))
                    && (lq.contains("в доллар") || lq.contains("в бакс") || lq.contains("в usd") || lq.contains("в usdt") || lq.contains("в евро") || lq.contains("в eur"));
            if (fromRub) {
                if (fromEur && eurRub > 0) {
                    sb.append("Точный расчёт на ").append(dateStamp).append(": ")
                            .append(formatCompactNum(amt)).append(" RUB = ").append(formatMoney2(amt / eurRub))
                            .append(" EUR (1 EUR = ").append(formatMoney2(eurRub)).append(" RUB). ");
                    anyRate = true;
                } else {
                    sb.append("Точный расчёт на ").append(dateStamp).append(": ")
                            .append(formatCompactNum(amt)).append(" RUB = ").append(formatMoney2(amt / usdRub))
                            .append(" USD (1 USD = ").append(formatMoney2(usdRub)).append(" RUB). ");
                    anyRate = true;
                }
            } else if (fromEur && eurRub > 0) {
                sb.append("Точный расчёт на ").append(dateStamp).append(": ")
                        .append(formatCompactNum(amt)).append(" EUR = ").append(formatMoney2(amt * eurRub))
                        .append(" RUB (1 EUR = ").append(formatMoney2(eurRub)).append(" RUB). ");
                anyRate = true;
            } else {
                String unit = lq.contains("usdt") ? "USDT" : "USD";
                sb.append("Точный расчёт на ").append(dateStamp).append(": ")
                        .append(formatCompactNum(amt)).append(' ').append(unit).append(" = ")
                        .append(formatMoney2(amt * usdRub)).append(" RUB (1 ").append(unit)
                        .append(" = ").append(formatMoney2(usdRub)).append(" RUB). ");
                anyRate = true;
            }
        }
        if (usdRub > 0) {
            sb.append("1 USD = ").append(formatMoney2(usdRub)).append(" RUB. ");
            anyRate = true;
        }
        if (eurRub > 0) {
            sb.append("1 EUR = ").append(formatMoney2(eurRub)).append(" RUB. ");
            anyRate = true;
        } else if (usdEur > 0) {
            sb.append("1 USD = ").append(formatMoney2(usdEur)).append(" EUR. ");
            anyRate = true;
        }
        if (usdRub > 0 && usdCny > 0) {
            sb.append("1 CNY = ").append(formatMoney2(usdRub / usdCny)).append(" RUB. ");
            anyRate = true;
        } else if (usdCny > 0) {
            sb.append("1 USD = ").append(formatMoney2(usdCny)).append(" CNY. ");
            anyRate = true;
        }
        if (usdRub <= 0 && usdGbp > 0) {
            sb.append("1 USD = ").append(formatMoney2(usdGbp)).append(" GBP. ");
            anyRate = true;
        }
        if (usdRub <= 0 && usdTry > 0) {
            sb.append("1 USD = ").append(formatMoney2(usdTry)).append(" TRY. ");
            anyRate = true;
        }
        if (usdKzt > 0) {
            sb.append("1 USD = ").append(formatMoney2(usdKzt)).append(" KZT. ");
            anyRate = true;
        }
        if (!anyRate) return hits;
        sb.append("Дата курса: ").append(dateStamp).append('.');

        String txt = sb.toString().trim();
        SearchHit hit = new SearchHit("[Курс валют] Актуальный курс (" + dateStamp + ")", "https://www.exchangerate-api.com/", txt, "Live FX");
        hit.pageExcerpt = txt;
        hits.add(hit);
        return hits;
    }

    public static double extractQueryAmount(String query) {
        if (query == null || query.isEmpty()) return -1.0;
        Matcher m = Pattern.compile("(?iu)(?:^|[^0-9.,])([0-9]+(?:[.,][0-9]+)?)\\s*(?:usdt|usd|eur|rub|btc|eth|ton|бакс\\p{L}*|доллар\\p{L}*|евро|рубл\\p{L}*|руб|\\$|€|₽)").matcher(query);
        if (m.find()) {
            return parseDoubleSafe(m.group(1).replace(',', '.'));
        }
        Matcher rev = Pattern.compile("(?iu)(?:\\$|€|₽)\\s*([0-9]+(?:[.,][0-9]+)?)").matcher(query);
        if (rev.find()) {
            return parseDoubleSafe(rev.group(1).replace(',', '.'));
        }
        return -1.0;
    }

    private static String extractFxDate(String json) {
        Matcher m = Pattern.compile("\"time_last_update_utc\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        if (m.find()) {
            String raw = m.group(1).trim();
            // e.g. "Thu, 19 Nov 2026 00:02:31 +0000" -> "19 Nov 2026"
            Matcher d = Pattern.compile("(\\d{1,2}\\s+[A-Za-z]{3}\\s+\\d{4})").matcher(raw);
            if (d.find()) {
                return d.group(1) + " (обновлено сегодня, " + currentDateRu() + ")";
            }
        }
        return currentDateRu();
    }

    public static String currentDateRu() {
        return new java.text.SimpleDateFormat("dd.MM.yyyy", Locale.US).format(new java.util.Date());
    }

    private static double parseDoubleSafe(String raw) {
        if (raw == null || raw.isEmpty()) return -1.0;
        try {
            return Double.parseDouble(raw);
        } catch (Throwable ignored) {
            return -1.0;
        }
    }

    public static String formatAdaptivePrice(double val) {
        if (!Double.isFinite(val)) return "";
        double abs = Math.abs(val);
        if (abs >= 100.0) return String.format(Locale.US, "%.2f", val);
        if (abs >= 1.0) return String.format(Locale.US, "%.2f", val);
        if (abs >= 0.01) return String.format(Locale.US, "%.4f", val).replaceAll("0+$", "").replaceAll("\\.$", "");
        if (abs >= 0.0001) return String.format(Locale.US, "%.6f", val).replaceAll("0+$", "").replaceAll("\\.$", "");
        return String.format(Locale.US, "%.8f", val).replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    private static String roundDecimalString(String raw) {
        double v = parseDoubleSafe(raw);
        return v > 0 ? formatAdaptivePrice(v) : raw;
    }

    private static String formatMoney2(double val) {
        return String.format(Locale.US, "%.2f", val);
    }

    private static String formatCompactNum(double val) {
        if (Math.abs(val - Math.rint(val)) < 1e-9) {
            return Long.toString(Math.round(val));
        }
        return String.format(Locale.US, "%.4f", val).replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    static String extractJsonNumber(String block, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)").matcher(block);
        return m.find() ? m.group(1) : "";
    }

    private static String extractJsonStringOrNumber(String block, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"?(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)\"?").matcher(block);
        return m.find() ? m.group(1) : "";
    }

    public static String extractWeatherCity(String query) {
        if (query == null) return "";
        String s = cleanSearchQuery(query)
                .replaceAll("(?iu)(?:^|\\s)(?:погода|погоды|погоду|погоде|прогноз|температура|какая|сейчас|сегодня|завтра|на завтра|в городе|г\\.|в|во|weather|forecast|today|tomorrow|in)(?=\\s|$)", " ")
                .replaceAll("[?!.,]+", " ")
                .replaceAll("\\s+", " ").trim();
        if (s.isEmpty()) return "";
        String low = s.toLowerCase(Locale.ROOT);
        if (low.equals("питер") || low.equals("питере") || low.equals("спб") || low.startsWith("санкт-петербург")) return "Санкт-Петербург";
        if (low.startsWith("москв")) return "Москва";
        if (low.startsWith("казан")) return "Казань";
        if (low.startsWith("новосибирск")) return "Новосибирск";
        if (low.startsWith("екатеринбург") || low.equals("екб")) return "Екатеринбург";
        if (low.startsWith("нижнем новгород") || low.startsWith("нижнего новгород")) return "Нижний Новгород";
        if (low.startsWith("краснодар")) return "Краснодар";
        if (low.startsWith("ростов")) return "Ростов-на-Дону";
        if (low.startsWith("минск")) return "Минск";
        if (low.startsWith("киев")) return "Киев";
        if (low.startsWith("алмат")) return "Алматы";
        if (low.startsWith("астан")) return "Астана";
        if (low.startsWith("ташкент")) return "Ташкент";
        if (low.startsWith("дуба")) return "Дубай";
        if (low.startsWith("стамбул")) return "Стамбул";
        if (low.startsWith("лондон")) return "Лондон";
        // Strip Russian prepositional ending -е for other single-word cities >= 5 chars (e.g. "Самаре" -> "Самара", "Омске" -> "Омск").
        if (!s.contains(" ") && s.length() >= 5 && low.endsWith("е") && !low.endsWith("ье")) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static List<SearchHit> fetchLiveWeatherHits(String rawQuery, SearchCtx ctx) {
        String city = extractWeatherCity(rawQuery);
        if (city.isEmpty()) return Collections.emptyList();
        String geoJson = fetchTextWithTtl(
                "https://geocoding-api.open-meteo.com/v1/search?name=" + urlEncode(city) + "&count=1&language=ru&format=json",
                ctx, CACHE_TTL_SEARCH_MS);
        // Russian feminine city fallback: e.g. "Самаре" -> stripped "Самар" -> retry "Самара".
        if ((geoJson == null || geoJson.isEmpty() || !geoJson.contains("\"latitude\""))
                && !city.contains(" ") && city.length() >= 3
                && (ctx == null || !ctx.cancelled.get())) {
            String rawLower = rawQuery == null ? "" : rawQuery.toLowerCase(Locale.ROOT);
            if (rawLower.contains(city.toLowerCase(Locale.ROOT) + "е")) {
                String femCandidate = city + "а";
                String femGeo = fetchTextWithTtl(
                        "https://geocoding-api.open-meteo.com/v1/search?name=" + urlEncode(femCandidate) + "&count=1&language=ru&format=json",
                        ctx, CACHE_TTL_SEARCH_MS);
                if (femGeo != null && femGeo.contains("\"latitude\"")) {
                    geoJson = femGeo;
                    city = femCandidate;
                }
            }
        }
        if (geoJson == null || geoJson.isEmpty()) return Collections.emptyList();
        double lat = parseDoubleSafe(extractJsonNumber(geoJson, "latitude"));
        double lon = parseDoubleSafe(extractJsonNumber(geoJson, "longitude"));
        String name = matchGroup1(JSON_PAGE_TITLE, geoJson);
        if (name.isEmpty()) {
            Matcher nm = Pattern.compile("\"name\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(geoJson);
            if (nm.find()) name = unescapeJsonString(nm.group(1));
        }
        if (!Double.isFinite(lat) || !Double.isFinite(lon) || (lat == 0 && lon == 0)) {
            return Collections.emptyList();
        }
        String fcUrl = String.format(Locale.US,
                "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,apparent_temperature,relative_humidity_2m,wind_speed_10m,weather_code&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&forecast_days=2&timezone=auto",
                lat, lon);
        String fcJson = fetchTextWithTtl(fcUrl, ctx, CACHE_TTL_NEWS_MS);
        SearchHit wh = parseOpenMeteoWeatherJson(fcJson, name.isEmpty() ? city : name);
        return wh == null ? Collections.emptyList() : Collections.singletonList(wh);
    }

    private static String extractJsonArrayItem(String block, String key, int index) {
        if (block == null || block.isEmpty() || index < 0) return "";
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(block);
        if (!m.find()) return "";
        String[] parts = m.group(1).split(",");
        if (index >= parts.length) return "";
        return parts[index].replace("\"", "").trim();
    }

    public static SearchHit parseOpenMeteoWeatherJson(String json, String cityLabel) {
        if (json == null || json.isEmpty()) return null;
        int curIdx = json.indexOf("\"current\"");
        if (curIdx < 0) return null;
        String curSlice = json.substring(curIdx, Math.min(json.length(), curIdx + 360));
        String tNow = extractJsonNumber(curSlice, "temperature_2m");
        if (tNow.isEmpty()) return null;
        String tFeel = extractJsonNumber(curSlice, "apparent_temperature");
        String hum = extractJsonNumber(curSlice, "relative_humidity_2m");
        String wind = extractJsonNumber(curSlice, "wind_speed_10m");
        String codeStr = extractJsonNumber(curSlice, "weather_code");
        int wmo = -1;
        try { if (!codeStr.isEmpty()) wmo = Integer.parseInt(codeStr); } catch (Throwable ignored) {}
        String desc = wmoCodeToRu(wmo);
        StringBuilder sb = new StringBuilder();
        sb.append(cityLabel).append(": ").append(tNow).append("°C");
        if (!tFeel.isEmpty()) sb.append(" (ощущается как ").append(tFeel).append("°C)");
        if (!desc.isEmpty()) sb.append(", ").append(desc);
        if (!hum.isEmpty()) sb.append(", влажность ").append(hum).append('%');
        if (!wind.isEmpty()) sb.append(", ветер ").append(wind).append(" км/ч");
        sb.append('.');
        int dailyIdx = json.indexOf("\"daily\"");
        if (dailyIdx >= 0) {
            String dailySlice = json.substring(dailyIdx, Math.min(json.length(), dailyIdx + 512));
            String tMinTmr = extractJsonArrayItem(dailySlice, "temperature_2m_min", 1);
            String tMaxTmr = extractJsonArrayItem(dailySlice, "temperature_2m_max", 1);
            String rainTmr = extractJsonArrayItem(dailySlice, "precipitation_probability_max", 1);
            if (!tMinTmr.isEmpty() || !tMaxTmr.isEmpty()) {
                sb.append(" Завтра:");
                if (!tMinTmr.isEmpty() && !tMaxTmr.isEmpty()) {
                    sb.append(" от ").append(tMinTmr).append("°C до ").append(tMaxTmr).append("°C");
                } else if (!tMaxTmr.isEmpty()) {
                    sb.append(" до ").append(tMaxTmr).append("°C");
                } else {
                    sb.append(" от ").append(tMinTmr).append("°C");
                }
                if (!rainTmr.isEmpty()) {
                    sb.append(", осадки ").append(rainTmr).append('%');
                }
                sb.append('.');
            }
        }
        SearchHit h = new SearchHit("Погода: " + cityLabel, "https://open-meteo.com/", sb.toString(), "Live Weather");
        h.pageExcerpt = sb.toString();
        return h;
    }

    private static String wmoCodeToRu(int code) {
        if (code == 0) return "ясно";
        if (code == 1 || code == 2) return "переменная облачность";
        if (code == 3) return "пасмурно";
        if (code == 45 || code == 48) return "туман";
        if (code >= 51 && code <= 57) return "морось";
        if (code >= 61 && code <= 67) return "дождь";
        if (code >= 71 && code <= 77) return "снег";
        if (code >= 80 && code <= 82) return "ливень";
        if (code >= 85 && code <= 86) return "снегопад";
        if (code >= 95) return "гроза";
        return "";
    }

    public static List<SearchHit> parseBingRssXml(String xml, int limit) {
        List<SearchHit> results = new ArrayList<>();
        if (xml == null || xml.isEmpty()) return results;
        Matcher itemM = BING_RSS_ITEM.matcher(xml);
        while (itemM.find() && results.size() < limit) {
            String block = itemM.group(1);
            String title = cleanHtmlText(extractTag(XML_TITLE, block));
            String url = unescapeHtml(extractTag(XML_LINK, block)).trim();
            String desc = cleanHtmlText(extractTag(XML_DESC, block));
            if (title.isEmpty() || url.isEmpty()) continue;
            results.add(new SearchHit(title, url, desc, "Bing Web"));
        }
        return results;
    }

    public static List<SearchHit> parseWikipediaGeneratorJson(String jsonText, String wikiHost, int limit) {
        List<SearchHit> results = new ArrayList<>();
        if (jsonText == null || jsonText.isEmpty()) return results;
        // Key-order independent page object scan inside "pages": { ... }
        Matcher pm = JSON_PAGES_OBJ.matcher(jsonText);
        int start = pm.find() ? pm.end() : 0;
        int pos = start;
        while (pos < jsonText.length() && results.size() < limit) {
            int objStart = jsonText.indexOf('{', pos);
            if (objStart < 0) break;
            int depth = 0;
            int objEnd = -1;
            boolean inStr = false;
            for (int i = objStart; i < jsonText.length(); i++) {
                char c = jsonText.charAt(i);
                if (c == '\\' && inStr) { i++; continue; }
                if (c == '"') inStr = !inStr;
                else if (!inStr) {
                    if (c == '{') depth++;
                    else if (c == '}') {
                        depth--;
                        if (depth == 0) { objEnd = i; break; }
                    }
                }
            }
            if (objEnd < 0) break;
            String block = jsonText.substring(objStart, objEnd + 1);
            String title = matchGroup1(JSON_PAGE_TITLE, block).trim();
            String extract = cleanHtmlText(matchGroup1(JSON_PAGE_EXTRACT, block));
            String url = matchGroup1(JSON_PAGE_FULLURL, block).trim();
            if (!title.isEmpty() && (!extract.isEmpty() || !url.isEmpty())) {
                if (url.isEmpty()) {
                    url = "https://" + wikiHost + "/wiki/" + urlEncode(title.replace(' ', '_'));
                }
                SearchHit hit = new SearchHit(title + " — Википедия", url, extract, "Wikipedia");
                hit.pageExcerpt = extract;
                results.add(hit);
            }
            pos = objEnd + 1;
        }
        return results;
    }

    public static List<SearchHit> parseHnAlgoliaJson(String jsonText, int limit) {
        List<SearchHit> results = new ArrayList<>();
        if (jsonText == null || jsonText.isEmpty()) return results;
        Matcher hm = JSON_HITS_ARR.matcher(jsonText);
        int pos = hm.find() ? hm.end() : 0;
        while (pos < jsonText.length() && results.size() < limit) {
            int objStart = jsonText.indexOf('{', pos);
            if (objStart < 0) break;
            int depth = 0;
            int objEnd = -1;
            boolean inStr = false;
            for (int i = objStart; i < jsonText.length(); i++) {
                char c = jsonText.charAt(i);
                if (c == '\\' && inStr) { i++; continue; }
                if (c == '"') inStr = !inStr;
                else if (!inStr) {
                    if (c == '{') depth++;
                    else if (c == '}') {
                        depth--;
                        if (depth == 0) { objEnd = i; break; }
                    }
                }
            }
            if (objEnd < 0) break;
            String block = jsonText.substring(objStart, objEnd + 1);
            String title = matchGroup1(JSON_PAGE_TITLE, block).trim();
            String url = matchGroup1(JSON_URL_FIELD, block).trim();
            if (!title.isEmpty() && url.startsWith("http")) {
                results.add(new SearchHit(title, url, "", "HackerNews"));
            }
            pos = objEnd + 1;
        }
        return results;
    }

    private static String extractTag(Pattern p, String block) {
        Matcher m = p.matcher(block);
        if (!m.find()) return "";
        String v = m.group(1);
        if (v.startsWith("<![CDATA[") && v.endsWith("]]>")) {
            v = v.substring(9, v.length() - 3);
        }
        return v;
    }

    public static List<SearchHit> parseDuckDuckGoHtml(String html, int limit) {
        List<SearchHit> results = new ArrayList<>();
        if (html == null || html.isEmpty()) return results;
        Matcher cm = DDG_RESULT_CONTAINER.matcher(html);
        boolean sawContainer = false;
        while (cm.find() && results.size() < limit) {
            sawContainer = true;
            String block = cm.group(1);
            Matcher am = DDG_RESULT_ANCHOR.matcher(block);
            if (!am.find()) continue;
            String href = unwrapDuckDuckGoHref(unescapeHtml(am.group(1)));
            String title = cleanHtmlText(am.group(2));
            String snip = "";
            Matcher sm = DDG_RESULT_SNIPPET.matcher(block);
            if (sm.find()) {
                snip = cleanHtmlText(sm.group(1));
            }
            if (title.isEmpty() || href.isEmpty() || href.startsWith("/")) continue;
            results.add(new SearchHit(title, href, snip, "DuckDuckGo"));
        }
        if (!sawContainer) {
            Matcher am = DDG_RESULT_ANCHOR.matcher(html);
            List<int[]> spans = new ArrayList<>();
            List<String> hrefs = new ArrayList<>();
            List<String> titles = new ArrayList<>();
            while (am.find()) {
                spans.add(new int[]{am.start(), am.end()});
                hrefs.add(unwrapDuckDuckGoHref(unescapeHtml(am.group(1))));
                titles.add(cleanHtmlText(am.group(2)));
            }
            for (int i = 0; i < spans.size() && results.size() < limit; i++) {
                String href = hrefs.get(i);
                String title = titles.get(i);
                if (title.isEmpty() || href.isEmpty() || href.startsWith("/")) continue;
                int segStart = spans.get(i)[1];
                int segEnd = (i + 1 < spans.size()) ? spans.get(i + 1)[0] : html.length();
                String tail = html.substring(segStart, segEnd);
                String snip = "";
                Matcher sm = DDG_RESULT_SNIPPET.matcher(tail);
                if (sm.find()) {
                    snip = cleanHtmlText(sm.group(1));
                }
                results.add(new SearchHit(title, href, snip, "DuckDuckGo"));
            }
        }
        return results;
    }

    public static List<SearchHit> parseDuckDuckGoLite(String html, int limit) {
        List<SearchHit> results = new ArrayList<>();
        if (html == null || html.isEmpty()) return results;
        Matcher m1 = DDG_LITE_LINK_CLS_FIRST.matcher(html);
        while (m1.find() && results.size() < limit) {
            String href = unwrapDuckDuckGoHref(unescapeHtml(m1.group(1)));
            String title = cleanHtmlText(m1.group(2));
            if (title.isEmpty() || href.isEmpty()) continue;
            results.add(new SearchHit(title, href, "", "DuckDuckGo Lite"));
        }
        if (results.isEmpty()) {
            Matcher m2 = DDG_LITE_LINK_HREF_FIRST.matcher(html);
            while (m2.find() && results.size() < limit) {
                String href = unwrapDuckDuckGoHref(unescapeHtml(m2.group(1)));
                String title = cleanHtmlText(m2.group(2));
                if (title.isEmpty() || href.isEmpty()) continue;
                results.add(new SearchHit(title, href, "", "DuckDuckGo Lite"));
            }
        }
        return results;
    }

    public static List<SearchHit> parseWikipediaJson(String jsonText, String wikiHost, int limit) {
        List<SearchHit> results = new ArrayList<>();
        if (jsonText == null || jsonText.isEmpty()) return results;
        Matcher m = WIKI_ITEM_TITLE.matcher(jsonText);
        while (m.find() && results.size() < limit) {
            String title = unescapeJsonString(m.group(1)).trim();
            String snippet = cleanHtmlText(unescapeJsonString(m.group(2)));
            if (title.isEmpty()) continue;
            String url = "https://" + wikiHost + "/wiki/" + urlEncode(title.replace(' ', '_'));
            results.add(new SearchHit(title + " — Википедия", url, snippet, "Wikipedia"));
        }
        return results;
    }

    public static List<SearchHit> parseDuckDuckGoInstantJson(String jsonText, int limit) {
        List<SearchHit> results = new ArrayList<>();
        if (jsonText == null || jsonText.isEmpty()) return results;
        String absText = matchGroup1(JSON_KV_ABSTRACT, jsonText).trim();
        String absUrl = matchGroup1(JSON_KV_ABSTRACT_URL, jsonText).trim();
        String heading = matchGroup1(JSON_KV_HEADING, jsonText).trim();
        if (!absText.isEmpty()) {
            SearchHit hit = new SearchHit(
                    heading.isEmpty() ? "Краткая справка" : heading,
                    absUrl.isEmpty() ? "https://duckduckgo.com" : absUrl,
                    absText,
                    "DuckDuckGo Instant"
            );
            hit.pageExcerpt = absText;
            results.add(hit);
        }
        Matcher m = JSON_KV_RELATED.matcher(jsonText);
        while (m.find() && results.size() < limit) {
            String firstUrl = unescapeJsonString(m.group(1)).trim();
            String text = cleanHtmlText(unescapeJsonString(m.group(2)));
            if (!text.isEmpty() && !firstUrl.isEmpty()) {
                String title = text.length() > 72 ? text.substring(0, 72) + "…" : text;
                results.add(new SearchHit(title, firstUrl, text, "DuckDuckGo Related"));
            }
        }
        if (results.isEmpty()) {
            Matcher rev = JSON_KV_RELATED_REV.matcher(jsonText);
            while (rev.find() && results.size() < limit) {
                String text = cleanHtmlText(unescapeJsonString(rev.group(1)));
                String firstUrl = unescapeJsonString(rev.group(2)).trim();
                if (!text.isEmpty() && !firstUrl.isEmpty()) {
                    String title = text.length() > 72 ? text.substring(0, 72) + "…" : text;
                    results.add(new SearchHit(title, firstUrl, text, "DuckDuckGo Related"));
                }
            }
        }
        return results;
    }

    private static String matchGroup1(Pattern p, String text) {
        Matcher m = p.matcher(text);
        return m.find() ? unescapeJsonString(m.group(1)) : "";
    }

    private static String unescapeJsonString(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                switch (next) {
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
                            } catch (Throwable ignored) {}
                        }
                        out.append(c);
                        break;
                    default: out.append(next); i++; break;
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static final Pattern JSON_LD_BODY_PAT = Pattern.compile(
            "(?is)<script[^>]*type=[\"']application/ld\\+json[\"'][^>]*>(.*?)</script>");
    private static final Pattern JSON_LD_TEXT_FIELD = Pattern.compile(
            "\"(?:description|articleBody|headline)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\]){30,1200})\"");
    private static final Pattern MAIN_ARTICLE_PAT = Pattern.compile(
            "(?is)<(article|main)\\b[^>]*>([\\s\\S]*?)</\\1>");

    public static String extractCleanPageText(String html, int maxChars) {
        if (html == null || html.isEmpty()) return "";
        String boundedHtml = html.length() > MAX_HTML_BYTES ? html.substring(0, MAX_HTML_BYTES) : html;
        StringBuilder sb = new StringBuilder();

        // Extract structured JSON-LD articleBody/description snippets first (clean, ad-free).
        Matcher ldM = JSON_LD_BODY_PAT.matcher(boundedHtml);
        while (ldM.find() && sb.length() < maxChars) {
            String ldJson = ldM.group(1);
            Matcher tfM = JSON_LD_TEXT_FIELD.matcher(ldJson);
            while (tfM.find() && sb.length() < maxChars) {
                String val = cleanHtmlText(unescapeJsonString(tfM.group(1)));
                if (val.length() >= 36 && !isBoilerplateNoise(val) && sb.indexOf(val) < 0) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(val);
                }
            }
        }

        // Strip chrome tags (<script>, <style>, <nav>, <header>, <footer>, <aside>, <form>).
        String body = SCRIPT_STYLE_STRIP.matcher(boundedHtml).replaceAll(" ");
        // Prefer <article> or <main> container when present.
        Matcher mainM = MAIN_ARTICLE_PAT.matcher(body);
        String focusBody = body;
        StringBuilder focused = new StringBuilder();
        while (mainM.find()) {
            focused.append(mainM.group(2)).append('\n');
        }
        if (focused.length() >= 120) {
            focusBody = focused.toString();
        }
        Matcher pm = PARAGRAPH_SPLIT.matcher(focusBody);
        while (pm.find() && sb.length() < maxChars) {
            String line = cleanHtmlText(pm.group(1));
            boolean hasMetric = line.length() >= 8 && line.matches(".*(?:[0-9]|\\$|€|₽|%|USD|RUB|EUR|TON|BTC|ETH|°C).*");
            if ((line.length() < 36 && !hasMetric) || isBoilerplateNoise(line)) continue;
            if (sb.indexOf(line) >= 0) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        if (sb.length() == 0) {
            String plain = cleanHtmlText(focusBody);
            if (plain.length() > maxChars) {
                return plain.substring(0, maxChars).trim() + "…";
            }
            return plain;
        }
        String res = sb.toString().trim();
        if (res.length() > maxChars) {
            res = res.substring(0, maxChars).trim() + "…";
        }
        return res;
    }

    private static boolean isStructuredLiveSource(SearchHit hit) {
        return hit != null && ("Live Market".equals(hit.source) || "Live FX".equals(hit.source)
                || "Live News".equals(hit.source) || "Live Weather".equals(hit.source)
                || "Calculator".equals(hit.source));
    }

    private static final String[] LYRICS_SPAM_MARKERS = {
            "detkisait.ru", "text-pesni", "teksty-pesen", "genius.com", "azlyrics.com",
            "amdm.ru", "megalyrics", "txtsong", "musixmatch", "pesni.guru", "karaoke.ru"
    };
    private static final Set<String> QUERY_STOP_WORDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "что", "как", "где", "когда", "кто", "это", "или", "для", "про", "при", "под", "над",
            "все", "всё", "мне", "мой", "твой", "его", "ее", "её", "их", "есть", "быть", "дай",
            "скажи", "покажи", "найди", "напиши", "подскажи", "сегодня", "сейчас", "актуальный",
            "актуальная", "актуальное", "текущий", "новый", "последний", "the", "and", "for", "with"
    ));

    public static List<SearchHit> filterAndRankHits(List<SearchHit> hits, String cleanedQuery, String rawQuery) {
        if (hits == null || hits.isEmpty()) return Collections.emptyList();
        String rq = (rawQuery == null ? "" : rawQuery).toLowerCase(Locale.ROOT);
        boolean wantsLyrics = rq.contains("песн") || rq.contains("текст песни") || rq.contains("аккорд") || rq.contains("lyrics");

        List<String> qTerms = new ArrayList<>();
        String[] parts = (cleanedQuery == null ? "" : cleanedQuery).toLowerCase(Locale.ROOT).split("[^a-zа-яё0-9]+");
        for (String p : parts) {
            if (p.length() >= 2 && !QUERY_STOP_WORDS.contains(p)) {
                qTerms.add(p.length() >= 5 ? p.substring(0, 4) : p);
            }
        }

        final class ScoredHit {
            final SearchHit hit;
            final int score;
            final int origIdx;
            ScoredHit(SearchHit h, int s, int idx) { this.hit = h; this.score = s; this.origIdx = idx; }
        }
        List<ScoredHit> scored = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            SearchHit hit = hits.get(i);
            if (isLowQualityHit(hit)) continue;
            if (!isStructuredLiveSource(hit) && !wantsLyrics) {
                String uLow = hit.url.toLowerCase(Locale.ROOT);
                boolean isLyricsJunk = false;
                for (String m : LYRICS_SPAM_MARKERS) {
                    if (uLow.contains(m)) { isLyricsJunk = true; break; }
                }
                if (isLyricsJunk) continue;
            }
            if (isStructuredLiveSource(hit)) {
                scored.add(new ScoredHit(hit, 1000 - i, i));
                continue;
            }
            String titleLow = hit.title.toLowerCase(Locale.ROOT);
            String bodyLow = (hit.snippet + " " + hit.pageExcerpt).toLowerCase(Locale.ROOT);
            int overlap = 0;
            for (String qt : qTerms) {
                if (titleLow.contains(qt)) overlap += 3;
                else if (bodyLow.contains(qt)) overlap += 1;
            }
            // Drop zero/weak-overlap generic search noise (e.g. "Мама, дай пять!" for TON coin queries!).
            if (!qTerms.isEmpty() && !"Wikipedia".equals(hit.source)) {
                int minOverlap = qTerms.size() >= 2 ? 2 : 1;
                if (overlap < minOverlap) {
                    continue;
                }
            }
            scored.add(new ScoredHit(hit, overlap, i));
        }
        Collections.sort(scored, (a, b) -> {
            int cmp = Integer.compare(b.score, a.score);
            return cmp != 0 ? cmp : Integer.compare(a.origIdx, b.origIdx);
        });
        List<SearchHit> out = new ArrayList<>(scored.size());
        for (ScoredHit sh : scored) out.add(sh.hit);
        return out;
    }

    public static boolean isLowQualityHit(SearchHit hit) {
        if (hit == null) return true;
        if (isStructuredLiveSource(hit) || "Wikipedia".equals(hit.source)) {
            return false;
        }
        String urlLow = hit.url.toLowerCase(Locale.ROOT);
        String combined = (hit.title + " " + hit.snippet + " " + hit.pageExcerpt).toLowerCase(Locale.ROOT);
        if (urlLow.contains("youtube.com/watch") || urlLow.contains("youtu.be/")
                || urlLow.contains("tiktok.com/") || urlLow.contains("instagram.com/")
                || urlLow.contains("pinterest.") || urlLow.contains("dzen.ru/video")
                || urlLow.contains("://ya.ru") || urlLow.contains("wap.yandex.")
                || urlLow.contains("360.yandex.") || urlLow.contains("yandex.ru/search")
                || urlLow.contains("google.com/search")) {
            return true;
        }
        if (isBoilerplateNoise(combined)) {
            return true;
        }
        return hit.snippet.isEmpty() && hit.pageExcerpt.isEmpty() && hit.title.length() < 12;
    }

    public static boolean isBoilerplateNoise(String line) {
        if (line == null || line.trim().isEmpty()) return true;
        String l = line.toLowerCase(Locale.ROOT);
        return l.contains("cookie") || l.contains("куки") || l.contains("политика конфиденциальности")
                || l.contains("privacy policy") || l.contains("terms of service")
                || l.contains("все права защищены") || l.contains("all rights reserved")
                || l.contains("skip to content") || l.contains("enable javascript")
                || l.contains("provided to youtube") || l.contains("auto-generated by youtube")
                || l.contains("released on:") || l.contains("music video by")
                || l.contains("читайте свежую и оперативную информацию")
                || l.contains("новости политики, экономики, общества")
                || l.contains("главные новости россии и мира")
                || l.contains("последние новости дня на сайте")
                || l.contains("подробнее на сайте")
                || l.contains("подписывайтесь на наш канал")
                || l.contains("смотреть онлайн бесплатно")
                || l.contains("слушать онлайн бесплатно")
                || l.contains("403 forbidden") || l.contains("404 not found")
                || l.contains("access denied") || l.contains("just a moment...")
                || l.contains("cloudflare") || l.contains("captcha");
    }

    public static String unwrapDuckDuckGoHref(String href) {
        if (href == null) return "";
        String url = href.trim();
        if (url.startsWith("//")) {
            url = "https:" + url;
        }
        int uddg = url.indexOf("uddg=");
        if (uddg >= 0) {
            int start = uddg + 5;
            int end = url.indexOf('&', start);
            String enc = end > start ? url.substring(start, end) : url.substring(start);
            try {
                return URLDecoder.decode(enc, StandardCharsets.UTF_8.name());
            } catch (Throwable ignored) {}
        }
        return url;
    }

    public static String formatHitsForPrompt(List<SearchHit> hits) {
        return formatHitsForPrompt(hits, 610);
    }

    public static String formatHitsForPrompt(List<SearchHit> hits, int maxTotalChars) {
        if (hits == null || hits.isEmpty()) return "";
        final int cap = Math.max(120, maxTotalChars);
        final int perHitCap = cap > 1000 ? 750 : 300;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hits.size() && sb.length() < cap; i++) {
            SearchHit h = hits.get(i);
            if (h == null) continue;
            String body;
            if (!h.snippet.isEmpty() && !h.pageExcerpt.isEmpty() && !h.pageExcerpt.contains(h.snippet)) {
                body = h.snippet + " " + h.pageExcerpt;
            } else {
                body = !h.pageExcerpt.isEmpty() ? h.pageExcerpt : h.snippet;
            }
            if (body.isEmpty()) body = h.title;
            int remaining = cap - sb.length();
            if (remaining < 48) break;
            int prefixLen = h.title.length() + 4;
            int maxBody = Math.min(perHitCap, remaining - prefixLen - 2);
            if (maxBody < 24) {
                maxBody = Math.min(perHitCap, remaining - 24);
            }
            if (maxBody < 16) break;
            if (body.length() > maxBody) {
                body = body.substring(0, Math.max(16, maxBody - 1)).trim() + "…";
            }
            String line = "- " + h.title + ": " + body;
            if (sb.length() + (sb.length() > 0 ? 1 : 0) + line.length() > cap) {
                int avail = cap - sb.length() - (sb.length() > 0 ? 1 : 0);
                if (avail < 24) break;
                line = line.substring(0, avail - 1).trim() + "…";
            }
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString().trim();
    }

    /**
     * Fetches a public HTTP(S) webpage and returns a clean readable text summary.
     * Blocks private, loopback, link-local, site-local, multicast, CGNAT, and metadata IPs (SSRF protection)
     * across both the initial URL and every redirect hop.
     */
    public static String fetchUrlReadableSummary(String rawUrl, int maxChars) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return "";
        String url = rawUrl.trim();
        if (!isSafePublicHttpUrl(url)) {
            return "";
        }
        int cap = Math.max(200, Math.min(4000, maxChars));
        String html = fetchTextBoundedSafe(url, null, true);
        if (html == null || html.isEmpty()) {
            return "";
        }
        return extractCleanPageText(html, cap);
    }

    public static boolean isSafePublicHttpUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        try {
            URL url = new URL(rawUrl.trim());
            String proto = url.getProtocol();
            if (!"https".equalsIgnoreCase(proto) && !"http".equalsIgnoreCase(proto)) {
                return false;
            }
            String host = url.getHost();
            if (host == null || host.trim().isEmpty()) return false;
            String hLow = host.trim().toLowerCase(Locale.ROOT);
            if ("localhost".equals(hLow) || hLow.endsWith(".localhost")
                    || hLow.endsWith(".local") || hLow.endsWith(".internal")
                    || hLow.endsWith(".home.arpa")) {
                return false;
            }
            if (isDisallowedIpLiteral(hLow)) {
                return false;
            }
            if (!ColgramNetworkPolicy.mustForbidSystemDns()) {
                InetAddress[] addrs = InetAddress.getAllByName(hLow);
                if (addrs == null || addrs.length == 0) return false;
                for (InetAddress addr : addrs) {
                    if (!isPublicRoutableAddress(addr)) {
                        return false;
                    }
                }
            } else {
                InetAddress dohAddr = ColgramDohResolver.resolveOrNull(hLow);
                if (dohAddr == null || !isPublicRoutableAddress(dohAddr)) {
                    return false;
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isDisallowedIpLiteral(String host) {
        String h = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1) : host;
        if ("0.0.0.0".equals(h) || "::1".equals(h) || "::".equals(h)) {
            return true;
        }
        return false;
    }

    private static boolean isPublicRoutableAddress(InetAddress addr) {
        if (addr == null) return false;
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return false;
        }
        byte[] raw = addr.getAddress();
        if (raw == null) return false;
        if (raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            if (b0 == 0 || b0 == 10 || b0 == 127) return false;
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return false; // CGNAT 100.64.0.0/10
            if (b0 == 169 && b1 == 254) return false;             // link-local / cloud metadata
            if (b0 == 172 && b1 >= 16 && b1 <= 31) return false;  // RFC1918
            if (b0 == 192 && b1 == 168) return false;             // RFC1918
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return false; // benchmarking
            if (b0 >= 224) return false;                          // multicast / reserved
        } else if (raw.length == 16) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) return false;                // IPv6 ULA fc00::/7
            if (b0 == 0xFE && (b1 & 0xC0) == 0x80) return false;  // IPv6 link-local fe80::/10
        }
        return true;
    }

    private static void addAllUnique(Map<String, SearchHit> map, List<SearchHit> items) {
        for (SearchHit hit : items) {
            String key = !hit.url.isEmpty() ? hit.url : hit.title;
            if (!key.isEmpty() && !map.containsKey(key)) {
                map.put(key, hit);
            }
        }
    }

    private static String fetchTextWithTtl(String url, SearchCtx ctx, long ttlMs) {
        long now = System.currentTimeMillis();
        synchronized (CACHE_LOCK) {
            CacheEntry<String> e = RAW_CACHE.get(url);
            if (e != null) {
                if (now < e.expiresAtMs) {
                    return e.value;
                }
                RAW_CACHE.remove(url);
            }
        }
        String body = fetchText(url, ctx);
        if (!body.isEmpty() && ttlMs > 0L) {
            synchronized (CACHE_LOCK) {
                RAW_CACHE.put(url, new CacheEntry<>(body, System.currentTimeMillis() + ttlMs));
            }
        }
        return body;
    }

    private static String fetchText(String url, SearchCtx ctx) {
        if (url == null || url.isEmpty()) return "";
        if ((ctx != null && ctx.cancelled.get()) || Thread.currentThread().isInterrupted()) {
            return "";
        }
        Proxy proxy = null;
        try {
            proxy = ColgramHttp.pickRelayProxy();
        } catch (Throwable ignored) {}
        String body = fetchTextBoundedOnce(url, proxy, ctx);
        if (body.isEmpty()
                && proxy != null
                && (ctx == null || !ctx.cancelled.get())
                && !Thread.currentThread().isInterrupted()
                && ColgramNetworkPolicy.isDirectFallbackAllowed()
                && ColgramLocalTranslator.shouldAllowNoProxyFallback()) {
            body = fetchTextBoundedOnce(url, Proxy.NO_PROXY, ctx);
        }
        return body;
    }

    private static String fetchTextBoundedSafe(String url, SearchCtx ctx, boolean enforcePublicSsrf) {
        if (url == null || url.isEmpty()) return "";
        if ((ctx != null && ctx.cancelled.get()) || Thread.currentThread().isInterrupted()) {
            return "";
        }
        Proxy proxy = null;
        try {
            proxy = ColgramHttp.pickRelayProxy();
        } catch (Throwable ignored) {}
        String body = fetchTextBoundedOnce(url, proxy, ctx, enforcePublicSsrf);
        if (body.isEmpty()
                && proxy != null
                && (ctx == null || !ctx.cancelled.get())
                && !Thread.currentThread().isInterrupted()
                && ColgramNetworkPolicy.isDirectFallbackAllowed()
                && ColgramLocalTranslator.shouldAllowNoProxyFallback()) {
            body = fetchTextBoundedOnce(url, Proxy.NO_PROXY, ctx, enforcePublicSsrf);
        }
        return body;
    }

    private static String fetchTextBoundedOnce(String startUrl, Proxy proxy, SearchCtx ctx) {
        return fetchTextBoundedOnce(startUrl, proxy, ctx, false);
    }

    private static String fetchTextBoundedOnce(String startUrl, Proxy proxy, SearchCtx ctx, boolean enforcePublicSsrf) {
        String currentUrl = startUrl;
        Proxy effectiveProxy = proxy != null ? proxy : Proxy.NO_PROXY;
        if (effectiveProxy == Proxy.NO_PROXY && !ColgramNetworkPolicy.isDirectFallbackAllowed()) {
            return "";
        }
        for (int hop = 0; hop <= 3; hop++) {
            if ((ctx != null && ctx.cancelled.get()) || Thread.currentThread().isInterrupted()) {
                return "";
            }
            if (enforcePublicSsrf && !isSafePublicHttpUrl(currentUrl)) {
                return "";
            }
            HttpURLConnection conn = null;
            try {
                URL url = new URL(currentUrl);
                String proto = url.getProtocol();
                if (!"https".equalsIgnoreCase(proto) && !"http".equalsIgnoreCase(proto)) {
                    return "";
                }
                if (!ColgramLocalTranslator.isProxyAllowedUnderPolicy(
                        effectiveProxy,
                        ColgramConfig.isMaxAnonymityEnabled(),
                        ColgramHttp.isExternalAnonymizingVpnActive())) {
                    return "";
                }
                conn = (HttpURLConnection) url.openConnection(effectiveProxy);
                conn.setInstanceFollowRedirects(false);
                // Set timeouts BEFORE ColgramPinnedConnection.create() so the copied connection inherits them!
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(SEARCH_CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(SEARCH_READ_TIMEOUT_MS);
                if (conn instanceof HttpsURLConnection) {
                    InetAddress via = null;
                    if (effectiveProxy.type() != Proxy.Type.SOCKS) {
                        try {
                            via = ColgramDohResolver.resolveOrNull(url.getHost());
                        } catch (Throwable ignored) {}
                    }
                    boolean hasSysVpn = false;
                    try { hasSysVpn = ColgramDpiBypass.activeSystemDpiVpn() != null; } catch (Throwable ignored) {}
                    if (via != null || effectiveProxy.type() == Proxy.Type.SOCKS || hasSysVpn) {
                        conn = ColgramPinnedConnection.create((HttpsURLConnection) conn, url, via, effectiveProxy);
                    } else if (ColgramLocalTranslator.shouldFailClosedWhenUnpinned(via, effectiveProxy)) {
                        conn.disconnect();
                        return "";
                    }
                }
                if (ctx != null) {
                    ctx.activeConns.add(conn);
                    if (ctx.cancelled.get()) {
                        return "";
                    }
                }
                conn.setConnectTimeout(SEARCH_CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(SEARCH_READ_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", ColgramPolymorphicStealth.pickBrowserUserAgent());
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,application/json;q=0.8,*/*;q=0.7");
                conn.setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) return "";
                    URL nextUrl = new URL(url, loc);
                    if ("https".equalsIgnoreCase(url.getProtocol()) && !"https".equalsIgnoreCase(nextUrl.getProtocol())) {
                        return "";
                    }
                    currentUrl = nextUrl.toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    return "";
                }
                String contentEnc = conn.getContentEncoding();
                String contentType = conn.getContentType();
                String charsetName = "UTF-8";
                if (contentType != null) {
                    Matcher csm = Pattern.compile("(?i)charset\\s*=\\s*[\"']?([A-Za-z0-9_.:-]+)").matcher(contentType);
                    if (csm.find()) {
                        String cand = csm.group(1).trim();
                        try {
                            if (java.nio.charset.Charset.isSupported(cand)) {
                                charsetName = cand;
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                InputStream rawIn = conn.getInputStream();
                if (contentEnc != null && contentEnc.toLowerCase(Locale.ROOT).contains("gzip")) {
                    rawIn = new java.util.zip.GZIPInputStream(rawIn);
                }
                try (InputStream is = new BufferedInputStream(rawIn);
                     ByteArrayOutputStream bos = new ByteArrayOutputStream(8192)) {
                    byte[] buf = new byte[8192];
                    int total = 0;
                    int n;
                    while (total < MAX_HTML_BYTES) {
                        if ((ctx != null && ctx.cancelled.get()) || Thread.currentThread().isInterrupted()) {
                            return "";
                        }
                        int toRead = Math.min(buf.length, MAX_HTML_BYTES - total);
                        n = is.read(buf, 0, toRead);
                        if (n == -1) break;
                        bos.write(buf, 0, n);
                        total += n;
                    }
                    return bos.toString(charsetName);
                }
            } catch (Throwable ignored) {
                return "";
            } finally {
                if (conn != null) {
                    if (ctx != null) {
                        ctx.activeConns.remove(conn);
                    }
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }
        return "";
    }

    private static boolean containsCyrillic(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '\u0400' && ch <= '\u04FF') return true;
        }
        return false;
    }

    private static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s, StandardCharsets.UTF_8.name());
        } catch (Throwable t) {
            return s;
        }
    }

    private static String cleanHtmlText(String s) {
        if (s == null) return "";
        String stripped = TAG_STRIP.matcher(s).replaceAll(" ");
        return unescapeHtml(stripped).replaceAll("\\s+", " ").trim();
    }

    private static String unescapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&nbsp;", " ")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–")
                .replace("&laquo;", "«")
                .replace("&raquo;", "»");
    }

    /** Lightweight recursive-descent math parser (safe on arbitrary input, zero eval/reflection). */
    private static final class ExprParser {
        private final String s;
        private int pos = -1;
        private int ch;

        ExprParser(String s) {
            this.s = s;
            nextChar();
        }

        private void nextChar() {
            ch = (++pos < s.length()) ? s.charAt(pos) : -1;
        }

        private boolean eat(int charToEat) {
            while (ch == ' ') nextChar();
            if (ch == charToEat) {
                nextChar();
                return true;
            }
            return false;
        }

        double parse() {
            double x = parseExpression();
            while (ch == ' ') nextChar();
            if (pos < s.length()) throw new IllegalArgumentException("Unexpected char");
            return x;
        }

        private double parseExpression() {
            double x = parseTerm();
            for (;;) {
                if (eat('+')) x += parseTerm();
                else if (eat('-')) x -= parseTerm();
                else return x;
            }
        }

        private double parseTerm() {
            double x = parseFactor();
            for (;;) {
                if (eat('*')) x *= parseFactor();
                else if (eat('/')) x /= parseFactor();
                else return x;
            }
        }

        private double parseFactor() {
            if (eat('+')) return parseFactor();
            if (eat('-')) return -parseFactor();
            double x;
            int startPos = this.pos;
            if (eat('(')) {
                x = parseExpression();
                if (!eat(')')) throw new IllegalArgumentException("Missing ')'");
            } else if ((ch >= '0' && ch <= '9') || ch == '.') {
                while ((ch >= '0' && ch <= '9') || ch == '.') nextChar();
                x = Double.parseDouble(s.substring(startPos, this.pos));
            } else {
                throw new IllegalArgumentException("Invalid token");
            }
            if (eat('^')) x = Math.pow(x, parseFactor());
            return x;
        }
    }
}

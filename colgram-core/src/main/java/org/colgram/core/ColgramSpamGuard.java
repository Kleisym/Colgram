package org.colgram.core;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Embedded Kleisym/Colemailer v3.4.19 spam/ping detector and diagnostic engine.
 *
 * Operates completely in-process on the logged-in Colgram account (no Telethon/api_id required)
 * while maintaining the exact three-layer Colemailer detection pipeline:
 *   1. Structural hard evidence (stealth mentions, invisible ghost chars, inline-bot/autoposter signatures)
 *   2. NFKC + spaced-letter + homoglyph de-obfuscation + weighted topic/routing/catalogue scoring
 *   3. Capped conversational dampeners + buyer-lead veto (protecting real customer questions)
 */
public final class ColgramSpamGuard {

    public static final int VERDICT_OK = 0;
    public static final int VERDICT_MUTE = 1;
    public static final int VERDICT_DELETE = 2;

    public static final int SPAM_THRESHOLD = 50;

    public static final String PING_REPLY = "reply";
    public static final String PING_UNCACHED_REPLY = "uncached_reply";
    public static final String PING_USERNAME = "username";
    public static final String PING_NAME = "name";
    public static final String PING_STEALTH = "stealth";
    public static final String PING_PHANTOM = "phantom";
    public static final String PING_UNKNOWN = "unknown";

    public static final int REPLY_NONE = 0;
    public static final int REPLY_TO_SELF = 1;
    public static final int REPLY_TO_OTHER = -1;
    public static final int REPLY_UNCACHED_SAME_CHAT = 2;

    private static final Pattern MASS_MENTION_TAG_RE = p(
            "(?<![\\p{L}0-9_])@(?:all|everyone|here|channel|admins?|все|всем|канал|чат|админы?)(?![\\p{L}0-9_])");
    private static final long INTERACTION_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_INTERACTION_CACHE = 4096;
    private static final ConcurrentHashMap<Long, Long> recentUserInteractedSenders = new ConcurrentHashMap<>();

    private static final int[][] FANCY_RANGES = {
            {0x1D400, 0x1D7FF}, {0xFF01, 0xFF5E}, {0x24B6, 0x24E9},
            {0x1F130, 0x1F189}, {0x1D00, 0x1D2B}, {0x2100, 0x214F}
    };
    private static final Pattern PHONETIC_SMALLCAPS_RE = Pattern.compile(
            "[\\u0262\\u026a\\u0274\\u0280\\u028f\\u0299\\u029c\\u029f\\u1d00-\\u1d2b]");

    private static final Pattern INVISIBLE_RE = Pattern.compile(
            "[\\u00ad\\u034f\\u061c\\u17b4\\u17b5\\u180b-\\u180e\\u200b-\\u200f\\u202a-\\u202e\\u2060-\\u206f\\u2800\\u3164\\u115f\\u1160\\ufe0e\\ufe0f\\ufeff\\uffa0\\ufff9-\\ufffb]|"
            + "[\\x{1BCA0}-\\x{1BCA3}\\x{E0000}-\\x{E007F}\\x{E0100}-\\x{E01EF}]");
    private static final Pattern STRICT_GHOST_RE = Pattern.compile(
            "[\\u00ad\\u034f\\u061c\\u17b4\\u17b5\\u180b-\\u180e\\u200b\\u200c\\u200e\\u200f\\u202a-\\u202e\\u2060-\\u206f\\u2800\\u3164\\u115f\\u1160\\ufeff\\uffa0\\ufff9-\\ufffb]|"
            + "[\\x{1BCA0}-\\x{1BCA3}\\x{E0000}-\\x{E007F}\\x{E0100}-\\x{E01EF}]");

    private static final long WINDOW_MS = 10 * 60 * 1000L;
    private static final long REPUTATION_TTL_MS = 6L * 60L * 60L * 1000L;
    private static final int MAX_REPUTATION_ENTRIES = 2048;
    private static final int MAX_TEMPLATE_ENTRIES = 2048;
    private static final int MIN_TEMPLATE_NORM_LEN = 28;
    private static final Set<String> SAFE_ENGLISH_HOMOGLYPH_WORDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "about", "above", "beach", "bench", "black", "bunch", "cheap", "check", "clean", "coach",
            "count", "dance", "earth", "empty", "exact", "happy", "heavy", "honey", "human", "match",
            "money", "month", "mouth", "names", "night", "ocean", "other", "outer", "party", "patch",
            "peace", "phone", "photo", "place", "plant", "point", "power", "reach", "scene", "shape",
            "south", "space", "stamp", "teach", "thank", "theme", "token", "touch", "track", "watch", "youth"
    )));

    private static final Pattern AUTH_SAFE_RE = p("(?:my\\.telegram\\.org|login\\s*code|confirmation\\s*code|код\\s+(?:входа|подтверждения))");
    private static final Pattern AD_DISCLOSURE_RE = p("(?:\\berid\\s*[:=]\\s*[a-z0-9_-]{3,}|(?<![\\p{L}0-9_])#(?:реклама|рекламный|промо|promo|ad|sponsored)(?![\\p{L}0-9_])|реклама\\s*[.,;]\\s*(?:ооо|ип|ао|пао|инн|erid)|инн\\s*\\d{10,12}\\b[^\\n]{0,40}\\berid\\b|маркировк\\w*\\s+реклам\\w*)");
    private static final Pattern AD_PROMO_PHRASE_RE = p("(?:на\\s+правах\\s+рекламы|партнерск\\w*\\s+(?:материал\\w*|интеграц\\w*|ссылк\\w*)|\\bреклам\\w*\\s+(?:пост\\w*|интеграц\\w*|услуг\\w*))");
    private static final Pattern CYR_RE = Pattern.compile("[а-я]");
    private static final Pattern LAT_RE = Pattern.compile("[a-z]");
    private static final Pattern GREEK_OR_SMALLCAPS_RE = Pattern.compile(
            "[\\u0370-\\u03ff\\u0262\\u026a\\u0274\\u0280\\u028f\\u0299\\u029c\\u029f\\u1d00-\\u1d2b]");
    private static final Pattern WORD_RE = Pattern.compile(
            "[0-9a-zа-я\\u0370-\\u03ff\\u0262\\u026a\\u0274\\u0280\\u028f\\u0299\\u029c\\u029f\\u1d00-\\u1d2b]+");
    private static final Pattern MASK_RE = p("(?:https?://\\S+|t\\.me/\\S+|telegram\\.me/\\S+|@[a-z0-9_]{3,32})");
    private static final Pattern SPACED_RE = p("(?<![\\p{L}0-9_])(?:[а-яa-z][.\\-_*•|·~/\\\\]{1,2}){3,}[а-яa-z](?![\\p{L}0-9_])");
    private static final Pattern SPACED_WS_RE = p("(?<![\\p{L}0-9_])(?:[а-яa-z] ){3,}[а-яa-z](?![\\p{L}0-9_])");
    private static final Pattern SPACED_STRIP_RE = Pattern.compile("[\\s.\\-_*•|·~/\\\\]");
    private static final Pattern CYR_DIGIT_MIX_RE = Pattern.compile(
            "(?:[а-я][03641]+[а-я]|(?<![0-9])(?:0[а-я]{2,}|0т\\b|[3641][а-я]{2,}))");
    private static final Pattern NUMBER_CYR_O_RE = Pattern.compile(
            "(?<!\\d)(\\d{1,3}\\s+)([о]{3})(?![а-яa-z])|(\\d+)([о]{2,3})(?![а-яa-z])");
    private static final Pattern TG_USER_URL_RE = Pattern.compile(
            "(?:tg://user\\?id=(\\d+)|tg://openmessage\\?user_id=(\\d+)|(?:https?://)?(?:t\\.me|telegram\\.me)/@id(\\d+)|tg://resolve\\?domain=([a-z0-9_]{3,32}))");
    private static final Pattern TG_RESOLVE_DOMAIN_RE = Pattern.compile(
            "(?:tg://resolve\\?domain=([a-z0-9_]{3,32})(?:[&#?]|$)|(?:https?://)?(?:t\\.me|telegram\\.me)/([a-z0-9_]{3,32})(?:/?(?:[?#]|$)))");
    private static final Set<String> RESERVED_TG_PATHS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "joinchat", "addstickers", "addemoji", "addlist", "share", "proxy", "socks", "iv",
            "login", "confirmphone", "setlanguage", "bg", "boost", "giftcode", "invoice", "c", "s", "m"
    )));
    private static final Pattern ZAZYVALA_RE = p(
            "(?:зазывал\\w*|созыв\\w*|общий\\s+сбор|все\\s+в\\s+чат|подъ[её]м|"
            + "просыпайтесь|выходите\\s+на\\s+связь|срочный\\s+сбор|актив\\s+в\\s+чат|"
            + "не\\s+спим|кто\\s+тут|живые\\s+есть|тегаю\\s+всех|пинг\\s+всех|"
            + "созываю|призыв\\w*\\s+(?:всех|чат|участник\\w*))");
    private static final Pattern COLD_AD_OUTREACH_RE = p(
            "(?:реклам\\w*\\s+в\\s+чат\\w*(?:\\s+не\\s+интересует)?|"
            + "интересует\\s+реклам\\w*|"
            + "предлага\\w*\\s+реклам\\w*|"
            + "рассылк\\w*\\s+(?:в|по)\\s+чат\\w*|"
            + "заказать\\s+рекламу|"
            + "купить\\s+рекламу|"
            + "(?:нужен|нужна|нужны)\\s+[^\\n?.!]{0,40}\\s+для\\s+(?:вашего|вашей|ваших|твоего|твоей|твоих)\\s+(?:проект\\w*|канал\\w*|чат\\w*|бизнес\\w*|бот\\w*|сайт\\w*|магазин\\w*)|"
            + "занимаемся\\s+(?:разработк\\w*|дизайн\\w*|продвижен\\w*|реклам\\w*|созданием|монтаж\\w*|оформлением))");
    private static final Pattern CYR_HANDLE_PAIR_RE = p(
            "(?<![\\p{L}0-9_@])@[\\p{L}0-9_]{3,32}\\s*[|/×✕•,]\\s*@[\\p{L}0-9_]{3,32}(?![\\p{L}0-9_])");
    private static final Pattern UNICODE_HANDLE_RE = p(
            "(?<![\\p{L}0-9_@])@([\\p{L}0-9_]{3,32})");
    private static final Pattern CYR_CHAR_RE = Pattern.compile("[\\u0400-\\u04ff]");
    private static final Pattern HAS_LETTER_RE = Pattern.compile("\\p{L}");
    private static final Pattern HAS_DIGIT_RE = Pattern.compile("\\d");
    private static final Pattern HANDLE_STRIP_RE = Pattern.compile("@[A-Za-z0-9_]{3,32}");
    private static final Pattern NON_WORD_STRIP_RE = Pattern.compile("[^\\p{L}0-9]+");
    private static final Pattern NON_ALNUM_CYR_RE = Pattern.compile("[^0-9a-zа-яё]");
    private static final Pattern HOMOGLYPH_LAT_ONLY_RE = Pattern.compile("^[aeopcxkymthbun03641]+$");
    private static final Pattern HOMOGLYPH_DECEPTIVE_CYR_RE = p(
            "^(?:ворк\\w*|курс\\w*|прайс\\w*|скуп\\w*|продам|продаю|продаем|куплю|мтс|"
            + "крипт\\w*|звезд\\w*|акк\\w*|бонус\\w*|казик\\w*|казино|интим\\w*|дроп\\w*|обнал\\w*|выплат\\w*|гарант\\w*)$");

    private static final String SIG_SEP = "(?:[:\\-—–•·\\s\\u27a1\\u2709\\u26a1\\ufe0f\\x{1F449}\\x{1F4E9}\\x{1F4F2}\\x{1F680}\\x{1F916}\\x{1F4AC}\\x{1F4E2}\\x{1F4E3}\\x{1F525}]*)";
    private static final Pattern[] SPAM_SIGNATURES = {
            p("(?:отправленн?о|передано|рассылаю|рассылка|рассылается|разослано|доставлено|опубликовано|запощено|размещено|постинг|автопост\\w*)\\s+(?:с\\s+помощью|при\\s+помощи|через|в|с)\\s*" + SIG_SEP + "@?[a-z0-9_]{3,32}\\b"),
            p("(?:переслано|отправил\\w*|разослал\\w*|доставил\\w*|запущено|сделано|созыв\\w*)\\s+(?:с\\s+помощью|при\\s+помощи|через|в|с)\\s*" + SIG_SEP + "(?:@[a-z0-9_]{3,32}\\b|(?:https?://)?(?:t\\.me|telegram\\.me)/[a-z0-9_+/]{3,}|(?:бот|bot)(?:а|у|е|ом|ы|ов|s)?\\b)"),
            p("(?:автопост\\w*|созыв\\w*)\\s*" + SIG_SEP + "(?:@[a-z0-9_]{3,32}\\b|(?:https?://)?(?:t\\.me|telegram\\.me)/[a-z0-9_+/]{3,}|(?:бот|bot)(?:а|у|е|ом|ы|ов|s)?\\b)"),
            p("\\b(?:sent|posted|broadcasted|powered|forwarded|delivered|launched)\\s+(?:via|by|with|through)\\s*" + SIG_SEP + "@?[a-z0-9_]{3,32}\\b"),
            p("(?:скрипт|софт|программ\\w*|бот)\\s+(?:для\\s+)?(?:рассыл|спам|автопост|инвайт|созыв|зазывал)\\w*\\s*" + SIG_SEP + "@?\\w+"),
            p("@[a-z0-9_]*(?:autopost|sender|spambot|postbot|mailer|repost|trafficbot|mailing|zazyval|sozyv|tagall|alltag|pingall)[a-z0-9_]*"),
            p("заказать\\s+(?:рассылку|спам|инвайтинг|созыв)")
    };

    private static final class LexiconRule {
        final Pattern pattern;
        final int points;
        final String label;
        final boolean strong;
        final String[] stems;

        LexiconRule(String regex, int points, String label, boolean strong, String... stems) {
            this.pattern = p(regex);
            this.points = points;
            this.label = label;
            this.strong = strong;
            this.stems = stems;
        }

        boolean mayMatch(String lowerText) {
            if (stems == null || stems.length == 0) return true;
            for (String s : stems) {
                if (lowerText.indexOf(s) >= 0) return true;
            }
            return false;
        }
    }

    private static final LexiconRule[] SPAM_LEXICON = {
            new LexiconRule("\\bзвезд\\w*|\\bstars?\\b|\\bzvezd\\w*", 20, "stars", false,
                    "звезд", "star", "zvezd"),
            new LexiconRule("\\bтон\\w{0,2}\\b|\\bton\\b|\\busdt\\b|\\bbtc\\b|\\beth\\b|крипт\\w*|\\bp2p\\b|обменник\\w*|биткоин\\w*|\\bbitcoin\\w*|\\bcrypto\\w*|\\bairdrop\\w*|\\bтокен\\w*|\\btokens?\\b", 20, "crypto", false,
                    "тон", "ton", "usdt", "btc", "eth", "крипт", "p2p", "обменник", "биткоин", "bitcoin", "crypto", "airdrop", "токен", "token"),
            new LexiconRule("\\bнфт\\b|\\bnft\\w*|подар(?:ок|ки|ков|ками|ке|очки)\\b|\\bфлор\\w*|\\bgifts?\\b", 20, "nft_gifts", false,
                    "нфт", "nft", "подар", "флор", "gift"),
            new LexiconRule("\\bголд\\w*|\\bgold\\b|\\bробукс\\w*|\\bгемы\\b|\\bдонат\\w*", 15, "game_currency", false,
                    "голд", "gold", "робукс", "гемы", "донат"),
            new LexiconRule("аккаунт\\w*|\\bакк(?:и|а|ов)?\\b|\\bсессии\\b|\\btdata\\b|виртуальн\\w*\\s+номер\\w*|\\bпремиум\\w*|\\bpremium\\b|\\bпремк\\w*|\\bбуст(?:ы|ов)?\\b|\\busernames?\\b", 20, "tg_goods", false,
                    "акк", "сессии", "tdata", "виртуальн", "премиум", "premium", "премк", "буст", "username"),
            new LexiconRule("\\bфиз(?:\\s*номер\\w*|\\s*сим\\w*|\\s*акк\\w*|ы|ов)?\\b|\\bе?-?сим(?:ки|ок|ка)?\\b|\\besim\\b|\\bсимк\\w*|\\bсим[-\\s]*карт\\w*|\\bнерег\\w*|\\bпод\\s+рег\\w*|\\bпри[её]м\\s+смс\\b|\\bотлеж\\w*\\b", 25, "sim_numbers", false,
                    "физ", "сим", "esim", "нерег", "под ", "под\t", "под\n", "прием", "приём", "отлеж"),
            new LexiconRule("заработ\\w*(?:\\s+(?:в\\s+день|в\\s+неделю|от\\s+\\d+|онлайн|на\\s+(?:крипт\\w*|удален\\w*)))?|зарабат\\w*|шабашк[а-яa-z0-9_]*|подработ[а-яa-z0-9_]*|нужн[оы]\\s+(?:\\d+(?:\\s*[-–—]\\s*\\d+)?\\s+)?(?:человек[а-яa-z0-9_]*|люд[а-яa-z0-9_]*|ребят[а-яa-z0-9_]*|работник[а-яa-z0-9_]*|сотрудник[а-яa-z0-9_]*|помощник[а-яa-z0-9_]*)|криптосигнал\\w*|сигнал\\w*\\s+(?:на\\s+)?(?:фьючерс\\w*|трейд\\w*|крипт\\w*|бинар\\w*)|памп\\w*\\s+канал\\w*|вип\\s*сигнал\\w*|\\bворк\\w*|\\bдоход\\w*(?:\\s+от\\s+\\d+)?|пассивн\\w*|без\\s+вложени\\w*|подработк\\w*|удаленн\\w*\\s+(?:работ\\w*|основ\\w*|заработ\\w*)|\\bопыт\\s+не\\s+нужен\\b|\\bбез\\s+опыта\\b|\\bот\\s+18\\s+лет\\b|\\bваканси(?:я|и)\\b|\\bтребу(?:ю|е)тся\\b|набор\\s+(?:в\\s+команду|людей|сотрудник\\w*)|момент(?:альн\\w*)?\\s+оплат\\w*|выплат\\w*\\s+(?:от|до|сразу|момент\\w*|кажд\\w*)|выгодн\\w*\\s+(?:тем\\w*|услови\\w*|курс\\w*)|репутац\\w*\\s+в\\s+тим\\w*|(?<!\\w)\\+rep\\b|\\bпрофит\\w*|инвест\\w*|\\bearn\\w*|\\bprofit\\w*|\\binvest\\w*|\\bсхем[ауы]\\b|\\bарбитраж\\w*", 35, "earnings", true,
                    "заработ", "зарабат", "шабашк", "подработ", "нужн", "сигнал", "памп", "ворк", "доход", "пассивн", "вложени", "подработк", "удаленн", "опыт", "18", "ваканси", "требу", "набор", "момент", "выплат", "выгодн", "репутац", "+rep", "профит", "инвест", "earn", "profit", "invest", "схем", "арбитраж"),
            new LexiconRule("казино|\\bcasino\\b|\\bkazino\\b|\\bказик\\w*|гемблинг|\\bazart\\b|\\b1win\\b|\\bstake\\b|ставк[иа]\\b(?:\\s+на\\s+спорт)?|букмекер\\w*|фриспин\\w*|промокод\\w*|джекпот\\w*|рулетк\\w*|прогноз\\w*\\s+на\\s+(?:спорт|матч)|\\bслоты\\b|\\bbet\\b|\\bбеттинг\\w*", 35, "gambling", true,
                    "казин", "casino", "kazino", "казик", "гемблинг", "azart", "1win", "stake", "ставк", "букмекер", "фриспин", "промокод", "джекпот", "рулетк", "прогноз", "слоты", "bet", "беттинг"),
            new LexiconRule("\\bинтим\\w*|\\b18\\s*\\+|\\bэро\\b|\\bслив\\w*|\\bприват\\w*\\s+канал|\\bonlyfans\\b|\\bнюдс\\w*|\\bnudes?\\b", 35, "adult", true,
                    "интим", "18", "эро", "слив", "приват", "onlyfans", "нюдс", "nude"),
            new LexiconRule("\\bклик(?:и|ов)\\b|\\bпросмотр(?:ы|ов)\\b\\s+(?:на|для)|\\bнакрутк\\w*|\\bподписчик(?:и|ов)\\b\\s+(?:на|в|для)", 20, "smm", false,
                    "клик", "просмотр", "накрутк", "подписчик"),
            new LexiconRule("\\bвербовк\\w*|\\bдроп\\w*\\b|\\bобнал\\w*|\\bкарты?\\s+(?:физ|юр)", 30, "fraud", true,
                    "вербовк", "дроп", "обнал", "карт"),
            new LexiconRule("выиграл\\w*|выигрыш\\w*|\\bприз\\w*|розыгрыш\\w*|халяв\\w*|\\bраздач\\w*|\\bраздаю\\b|бесплатн\\w*|\\bgiveaway\\w*|\\bбонус\\w*|получи(?:ть|те)?\\s+(?:приз|бонус|подарок|деньги)", 25, "prize", false,
                    "выигр", "приз", "розыгрыш", "халяв", "раздач", "раздаю", "бесплатн", "giveaway", "бонус", "получи"),
            new LexiconRule("пиар\\w*\\s+в\\s+\\d+|\\b\\d+\\s+чат(?:ах|ов|а)\\b|прода(?:м|ю)\\s+рекламу\\s+в\\s+(?:чат|канал|\\d)|взаимн\\w*\\s+пиар\\w*|\\bвп\\b|рассылк\\w*\\s+по\\s+(?:чатам|лс|базе)|\\bинвайт\\w*|\\bрепост(?:ы|ов)?\\s*:|\\bкуплю\\s+чат\\w*", 25, "ad_services", false,
                    "пиар", "чат", "рекламу", "вп", "рассылк", "инвайт", "репост"),
            new LexiconRule("делаю\\s+(?:ботов|бота|сайт\\w*|дизайн\\w*|аватар\\w*|монтаж\\w*|рекламу)|на\\s+заказ\\b|\\bуслуг\\w*|разработ\\w*\\s+(?:бот|сайт)\\w*|занимаемся\\s+(?:разработк\\w*|дизайн\\w*|продвижен\\w*|реклам\\w*|созданием|монтаж\\w*)", 20, "services", false,
                    "делаю", "заказ", "услуг", "разработ", "занимаемся"),
            new LexiconRule("\\b(?:мой|мою|наш|нашу)\\s+(?:канал\\w*|чат\\w*|бот\\w*|магазин\\w*|проект\\w*|групп\\w*)|\\bподпис(?:ывайся|ывайтесь|ись|итесь)\\b|\\bжми\\s+(?:сюда|ниже|на\\s+кнопку|по\\s+кнопке)\\b|\\bпереходи\\s+(?:сюда|по\\s+ссылке|в\\s+канал|в\\s+бот)\\b|\\bуспей\\s+(?:забрать|подписаться|войти)\\b|\\bзаход(?:и|ите)\\b|\\bвступ(?:ай|айте)\\b|\\bзалета(?:й|йте)\\b|\\bjoin\\s+(?:my|our|us)\\b|\\bsubscribe\\b", 25, "self_promo", false,
                    "мой", "мою", "наш", "подпис", "жми", "переходи", "успей", "заход", "вступ", "залета", "join", "subscribe"),
            new LexiconRule("\\bsteam\\b|\\bстим\\w*|пополнени\\w*|\\bбаланс\\w*|\\bпродаж[уеа]\\b|\\bзаказам\\b|открыт\\s+к\\s+заказам|всегда\\s+на\\s+связи|\\bгаранти[яию]\\b|\\bгифт\\w*|\\bpsn\\b|\\bxbox\\b|\\bcs2\\b|\\bcs:?go\\b|\\bvalorant\\b|\\bвалорант\\w*|\\bпополн(?:ю|яю|ить)\\b", 25, "gaming_topup", false,
                    "steam", "стим", "пополн", "баланс", "продаж", "заказ", "связи", "гаранти", "гифт", "psn", "xbox", "cs2", "cs", "valorant", "валорант"),
            new LexiconRule("\\bгарант\\w*|\\bэскроу\\b|\\bescrow\\b|сделк\\w*\\s+через\\s+гарант\\w*|\\bвбивер\\w*", 25, "escrow_garant", false,
                    "гарант", "эскроу", "escrow", "вбивер"),
            new LexiconRule("\\d+\\s*зв\\b|тг\\s*старс|tg\\s*stars|\\bfragment\\b|\\bфрагмент\\w*|плюш\\s*пепе|plush\\s*pepe", 20, "stars_short", false,
                    "зв", "старс", "stars", "fragment", "фрагмент", "пепе", "pepe"),
            new LexiconRule("\\bвериф\\w*|\\bkyc\\b|\\bдроповод\\w*|лк\\s*банк\\w*|пушкинск\\w*|аренд\\w*\\s+карт\\w*|скупк\\w*\\s+лк|(?:тиньк\\w*|сбер\\w*|альф\\w*)\\s+лк", 35, "bank_kyc_fraud", true,
                    "вериф", "kyc", "дроповод", "лк", "пушкинск", "аренд", "скупк"),
            new LexiconRule("подписк\\w*\\s+(?:vpn|впн|прокси|proxy)|дешев\\w*\\s+(?:vpn|впн|прокси|proxy)|\\bvless\\b|\\bshadowsocks\\b|\\btrojan\\b", 15, "vpn_proxy_subs", false,
                    "подписк", "дешев", "vpn", "впн", "прокси", "proxy", "vless", "shadowsocks", "trojan"),
            new LexiconRule("\\bкриптобот\\w*|\\bcryptobot\\b|чек(?:и|ов)\\s+(?:на|в|от)|\\bрефк\\w*|реферальн\\w*|\\bтапалк\\w*|\\bаирдроп\\w*|\\bклейм\\w*", 25, "referral_tap", false,
                    "криптобот", "cryptobot", "чек", "рефк", "реферальн", "тапалк", "аирдроп", "клейм"),
            new LexiconRule("теги\\s+в\\s+чатах\\s+не\\s+читаю|в\\s+чате\\s+не\\s+сижу|лс\\s+онли|\\bdm\\s+only\\b|чекай\\s+био|вся\\s+инфа\\s+в\\s+профиле|в\\s+(?:био|профиле)(?:\\s|$|[.,!])", 30, "autoposter_footer", true,
                    "теги", "не сижу", "лс онли", "dm only", "био", "профиле"),
            new LexiconRule("\\b[1-3]/[1-7][248]\\b|\\bcpm\\b|цена\\s+поста|закуп\\s+реклам\\w*|свободн\\w*\\s+мест\\w*|сетк\\w*\\s+канал\\w*|рекламн\\w*\\s+мест\\w*", 25, "channel_ad_exchange", false,
                    "/", "cpm", "цена поста", "закуп", "мест", "сетк")
    };

    private static final String[] SALE_VERB_STEMS = {
            "прода", "скуп", "куп", "покупа", "обмен", "сда", "предлага", "оказыва", "отда",
            "дарю", "разда", "делаю", "помогу", "ищ", "требу",
            "принима", "прием", "приём", "возьму", "момент", "выплат", "выгодн", "открыт", "связи", "пополн",
            "обращайтесь", "дешев", "недорого", "курсу", "рынка", "наличии", "цена", "прайс",
            "sell", "buy", "cheap"
    };
    private static final String[] SELLER_ASK_STEMS = {
            "купи", "покупай", "закаж", "заказыва", "нужн", "хочешь", "хотите"
    };

    private static final int CF_NON_BMP = 1;
    private static final int CF_FANCY_OR_COMPAT = 1 << 1;
    private static final int CF_AT = 1 << 2;
    private static final int CF_SLASH = 1 << 3;
    private static final int CF_DIGIT = 1 << 4;
    private static final int CF_SPACED_SEP = 1 << 5;
    private static final int CF_CYR = 1 << 6;
    private static final int CF_LAT = 1 << 7;
    private static final int CF_GREEK_OR_SMALLCAPS = 1 << 8;
    private static final int CF_HASH = 1 << 9;
    private static final int CF_COLON_EQ = 1 << 10;
    private static final int CF_QUESTION = 1 << 11;
    private static final int CF_NEWLINE = 1 << 12;
    private static final int CF_GHOST = 1 << 13;
    private static final int CF_UPPER = 1 << 14;
    private static final int CF_YO = 1 << 15;
    private static final int CF_SPACED_WS_CANDIDATE = 1 << 16;

    private static boolean containsAnyStem(String lowerText, String[] stems) {
        for (String s : stems) {
            if (lowerText.indexOf(s) >= 0) return true;
        }
        return false;
    }

    private static boolean isGhostChar(char c) {
        return c == '\u00ad' || c == '\u034f' || c == '\u061c'
                || c == '\u17b4' || c == '\u17b5'
                || (c >= '\u180b' && c <= '\u180e')
                || (c >= '\u200b' && c <= '\u200f')
                || (c >= '\u202a' && c <= '\u202e')
                || (c >= '\u2060' && c <= '\u206f')
                || c == '\ufeff' || c == '\u3164'
                || c == '\u115f' || c == '\u1160' || c == '\u2800' || c == '\uffa0'
                || c == '\ufe0e' || c == '\ufe0f';
    }

    private static boolean isSmallCapsOrGreekChar(char c) {
        return (c >= '\u0370' && c <= '\u03ff')
                || (c >= '\u1d00' && c <= '\u1d2b')
                || c == '\u0262' || c == '\u026a' || c == '\u0274'
                || c == '\u0280' || c == '\u028f' || c == '\u0299'
                || c == '\u029c' || c == '\u029f';
    }

    private static boolean isSpacedSepChar(char c) {
        return c == '.' || c == '-' || c == '_' || c == '*'
                || c == '\u2022' || c == '|' || c == '\u00b7' || c == '~' || c == '/' || c == '\\';
    }

    /** Single O(N) zero-allocation character-classification pass guarding NFKC & regex dispatch. */
    private static int classifyChars(String s) {
        if (s == null || s.isEmpty()) return 0;
        int flags = 0;
        int n = s.length();
        int singleCyrSpaceChain = 0;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                boolean isAsciiLetter = false;
                if (c >= 'a' && c <= 'z') {
                    flags |= CF_LAT;
                    isAsciiLetter = true;
                } else if (c >= 'A' && c <= 'Z') {
                    flags |= CF_LAT | CF_UPPER;
                    isAsciiLetter = true;
                } else if (c >= '0' && c <= '9') {
                    flags |= CF_DIGIT;
                } else if (c == '@') {
                    flags |= CF_AT;
                } else if (c == '/') {
                    flags |= CF_SLASH | CF_SPACED_SEP;
                } else if (c == '#') {
                    flags |= CF_HASH;
                } else if (c == ':' || c == '=') {
                    flags |= CF_COLON_EQ;
                } else if (c == '?') {
                    flags |= CF_QUESTION;
                } else if (c == '\n' || c == '\r') {
                    flags |= CF_NEWLINE;
                } else if (c == '.' || c == '-' || c == '_' || c == '*' || c == '|' || c == '~' || c == '\\') {
                    flags |= CF_SPACED_SEP;
                }
                if (isAsciiLetter) {
                    if (singleCyrSpaceChain == 0 || singleCyrSpaceChain == 2 || singleCyrSpaceChain == 4 || singleCyrSpaceChain == 6) {
                        singleCyrSpaceChain++;
                        if (singleCyrSpaceChain >= 7) {
                            flags |= CF_SPACED_WS_CANDIDATE;
                        }
                    } else {
                        singleCyrSpaceChain = 0;
                    }
                } else if (c == ' ') {
                    // Track "а б в г" / "s c a m" single-letter space runs accurately without allocating.
                    if (singleCyrSpaceChain == 1 || singleCyrSpaceChain == 3 || singleCyrSpaceChain == 5) {
                        singleCyrSpaceChain++;
                    } else {
                        singleCyrSpaceChain = 0;
                    }
                } else {
                    singleCyrSpaceChain = 0;
                }
                continue;
            }
            if (Character.isSurrogate(c)) {
                flags |= CF_NON_BMP | CF_FANCY_OR_COMPAT;
                singleCyrSpaceChain = 0;
                continue;
            }
            if ((c >= 'а' && c <= 'я') || (c >= 'А' && c <= 'Я')) {
                flags |= CF_CYR;
                if (c <= 'Я') flags |= CF_UPPER;
                if (singleCyrSpaceChain == 0 || singleCyrSpaceChain == 2 || singleCyrSpaceChain == 4 || singleCyrSpaceChain == 6) {
                    singleCyrSpaceChain++;
                    if (singleCyrSpaceChain >= 7) {
                        flags |= CF_SPACED_WS_CANDIDATE;
                    }
                } else {
                    singleCyrSpaceChain = 0;
                }
                continue;
            }
            if (c == 'ё' || c == 'Ё') {
                flags |= CF_CYR | CF_YO;
                if (c == 'Ё') flags |= CF_UPPER;
                if (singleCyrSpaceChain == 0 || singleCyrSpaceChain == 2 || singleCyrSpaceChain == 4 || singleCyrSpaceChain == 6) {
                    singleCyrSpaceChain++;
                    if (singleCyrSpaceChain >= 7) {
                        flags |= CF_SPACED_WS_CANDIDATE;
                    }
                } else {
                    singleCyrSpaceChain = 0;
                }
                continue;
            }
            singleCyrSpaceChain = 0;
            if (isGhostChar(c)) {
                flags |= CF_GHOST;
            }
            if (isSmallCapsOrGreekChar(c)) {
                flags |= CF_GREEK_OR_SMALLCAPS | CF_FANCY_OR_COMPAT;
            } else if (isSpacedSepChar(c)) {
                flags |= CF_SPACED_SEP;
            }
            // Any non-ASCII character outside standard BMP Cyrillic/common punctuation may decompose under NFKC
            // (e.g. combining marks U+0300+, fullwidth U+FF01..FF5E, enclosed alphanumerics, superscripts, ligatures, etc.)
            if (c >= 0x00A0 && !(c == '₽' || c == '€' || c == '—' || c == '–' || c == '«' || c == '»'
                    || c == '„' || c == '“' || c == '”' || c == '’' || c == '‘' || c == '№'
                    || c == '•' || c == '·' || c == '✅' || c == '✔' || c == '❗' || c == '❕'
                    || c == '⭐' || c == '⚡' || c == '⚠' || c == '✉' || c == '☎' || c == '✍'
                    || c == '➡' || c == '⬇' || c == '‼')) {
                flags |= CF_FANCY_OR_COMPAT;
            }
        }
        return flags;
    }

    private static final Set<String> BUYER_BLOCKING_TOPICS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "earnings", "gambling", "adult", "fraud", "prize", "self_promo",
            "services", "crypto", "nft_gifts", "tg_goods", "sim_numbers"
    )));

    private static final Pattern CARRIER_RE = p("\\b(?:билайн\\w*|мтс|мегафон\\w*|теле2|tele2|йота|yota|сб[-\\s]*моб\\w*|сбермоб\\w*|т[-\\s]*мобайл\\w*|тинькофф\\s*моб\\w*|ростелеком\\w*)\\b");
    private static final Pattern PROMO_RE = p("\\b(?:бонус\\w*|промокод\\w*|купон\\w*|к[еэ]шб[еэ]к\\w*|акци[яи]|скидк\\w*|бесплатн\\w*|халяв\\w*|розыгрыш\\w*|раздач\\w*|выигр\\w*|вывод\\w*|оптом|опт\\b)");
    private static final Pattern SALE_VERB_RE = p("\\b(?:продам|продаю|продается|продаем|продажа|скупаю|скупка|скупаем|куплю|покупаю|обменяю|обмен|сдам|сдаю|предлагаю|предлагаем|оказываю|оказываем|отдам|отдаю|дарю|раздаю|раздача|делаю|помогу|ищу\\s+менеджер\\w*|ищ(?:у|ем)\\s+(?:партнер\\w*|админ\\w*|людей|сотрудник\\w*|работник\\w*)|требу(?:ю|е)тся|принима(?:ю|ем)|при[её]м\\s+(?:смс|номер\\w*|физ\\w*|акк\\w*)|возьму\\s+(?:под|на\\s+ворк|на\\s+рег\\w*|физ\\w*|сим\\w*|акк\\w*)|момент(?:альн\\w*)?\\s+оплат\\w*|выплат\\w*\\s+(?:момент\\w*|сразу|от\\b)|выгодн\\w*\\s+(?:тем\\w*|услови\\w*|курс\\w*)|открыт\\s+к\\s+заказам|всегда\\s+на\\s+связи|пополн(?:ю|яю|ение)|обращайтесь|дешевле|дешево|выгодно|недорого|по\\s+курсу|ниже\\s+рынка|купить\\s+можно|в\\s+наличии|цена\\s+за|прайс\\s*:|sell\\w*|buy\\w*|cheap\\w*)\\b");
    private static final Pattern SELLER_ASK_RE = p("\\b(?:купишь|купите|покупайте|покупай|закажи|заказывай|нужн[ыао]\\s+(?:звезд|акк|подписчик|просмотр|клик|реклам|бусты|премиум)|хочешь\\s+(?:заработать|зарабатывать|звезд|бесплатн|подарок|подарки|премиум)|хотите\\s+(?:заработать|зарабатывать))");
    private static final Pattern ROUTING_RE = p("(?:пиш(?:и|ите)|писать|связь|обращаться|отпиш(?:и|ите)|стучи(?:те)?|жду|заказ|менеджер\\w*|contact|для\\s+заказа|купить)\\s*(?:в\\s+лс|в\\s+личку|в\\s+пм|сюда|тут|мне)?\\s*[:\\-—–]?\\s*@\\w+");
    private static final Pattern EMOJI_ROUTING_RE = p("(?:📩|👉|📲|💬|✍️|✍|✉️|☎️|📞|➡️|⬇️)\\s*(?:в\\s+лс|пишите|связь|обращаться)?\\s*@\\w+");
    private static final Pattern DM_CTA_RE = p("(?:\\bв\\s+лс\\b|\\bв\\s+личк\\w*|\\bв\\s+пм\\b|\\bлс\\s+открыт\\w*|\\bпиш(?:и|ите)\\b|\\bписать\\s+(?:сюда|мне|в\\s+лс|в\\s+личк\\w*)|\\bнапиш(?:и|ите)\\b|\\bотпиш(?:и|ите)\\w*|\\bстуч(?:и|ите)\\b|подробн\\w*|ссылка\\s+в\\s+(?:профиле|био|описании)|\\bв\\s+био\\b|\\bпо\\s+ссылке\\b|жми(?:\\s+сюда)?\\b|кликай\\w*|переходи\\w*|\\bтык(?:ай)?\\b|\\bуспей\\b|\\bdm\\b|\\bpm\\b|\\bwrite\\s+me\\b|\\bcontact\\b)");
    private static final Pattern PRICE_RE = p("\\d+(?:[\\s.,]\\d{3})*(?:[.,]\\d+)?\\s*(?:₽|руб\\w*|р\\b|к\\b|k\\b|тыс\\.?|\\$|usd[t]?\\w*|€|грн|тг|(?:⭐|🌟|💲|💎)\\ufe0f?|зв(?:езд\\w*)?|stars?\\b|ton\\b|тон\\b)|(?:\\$|💲\\ufe0f?)\\s*\\d+");
    private static final Pattern LINK_RE = p("t\\.me/(?:\\+|joinchat/|m/[a-z0-9_-]+|[a-z0-9_]{5,})|telegram\\.me/|https?://\\S+");
    private static final Pattern PRIVATE_LINK_RE = p("t\\.me/(?:\\+|joinchat/|m/[a-z0-9_-]+)|t\\.me/[a-z0-9_]*bot\\b|\\?start=");
    private static final Pattern TG_BUSINESS_DM_LINK_RE = p("(?:https?://)?(?:t\\.me|telegram\\.me)/m/[a-z0-9_-]{4,}");
    private static final Pattern DEST_RE = p("(?:https?://)?(?:t\\.me|telegram\\.me)/([a-z0-9_+/-]+)");
    private static final Pattern HANDLE_RE = p("(?<![\\w@])@([a-zA-Z0-9_]{4,32})");
    private static final Pattern CONVO_RE = p("\\b(?:я|мне|меня|мы|нас|ты|тебе|тебя|привет|ку|здравствуйте|спасибо|спс|лол|хах\\w*|ок|понял\\w*|ага|угу|да|нет|тоже)\\b");
    private static final Pattern CATALOG_PRICE_ROW_RE = p("(?:\\(\\+?\\d{1,4}\\)|\\b(?:19|20)\\d{2}\\b|\\b\\d+\\s*(?:минут(?:а|ы)?|час(?:а|ов)?|сут(?:ки|ок)|д(?:ень|ня|ней))\\b|[а-яa-z]{3,})[^\\n]{0,60}?\\s[-–—:=]\\s*(?:(?:[💎💲⭐🌟]\\ufe0f?\\s*)?по\\s+курсу[^\\n|]{0,35}|\\d+(?:[.,]\\d+)?\\s*(?:[⭐🌟💎💲Ⓥ]\\ufe0f?|\\bv\\b|звезд\\w*|₽|руб\\w*|р\\b|ton\\b|тон\\b|\\$|€)?)(?:\\s*\\|\\s*[^|\\n]{1,35}){0,4}(?:\\s*\\([^)\\n]{0,30}\\))?\\s*$");
    private static final Pattern SELLER_HEADER_RE = p("\\b(?:в\\s+продаже|прайс(?:[- ]лист)?|актуальн\\w*\\s+(?:цен\\w*|прайс\\w*)|наличие|каталог|price\\s*list|(?:репост\\w*|размещени\\w*|тариф\\w*)\\s*:)");
    private static final Pattern CONTACT_SECTION_RE = p("\\b(?:купить|заказать|отзывы|обратная\\s+связь|для\\s+заказа|контакты|reviews|order|contact)\\b");
    private static final Pattern JOIN_PROMO_RE = p("\\b(?:присоединяй(?:ся|тесь)|заход(?:и|ите)|вступ(?:ай|айте)|залета(?:й|те))\\b");
    private static final Pattern CATALOG_BULLET_RE = Pattern.compile("^(?:[·•▪▫▪◾◽\\-—\\*✅✔☑🔹🔸🔵🟢❗❕]|\\d+[.\\)\\-—]|[1-9]️⃣)\\s*");
    private static final Pattern BANNER_RE = Pattern.compile("^(?:🔥|⚡|📢|📣|💎|💰|💸|💵|🚀|🚨|❗|‼|⚠|⭐|🌟|💥|🎯|👉|📩|📲|💬|🎁|🤑|📈|🆕|🔝)");
    private static final Pattern ASSET_SPEC_RE = p("\\b(?:канал[ыа]?|чат[ыа]?|групп[уыа]|сетк[уи]|баз[уы])\\b");
    private static final Pattern BUYER_PURCHASE_RE = p("\\b(?:куплю|купить|покупаю|возьму)\\s+(?:у\\s+тебя\\s+|у\\s+вас\\s+)?(?:\\d+\\s+)?(?:рекламу|пост\\w*|закреп\\w*|место|слот\\w*|размещени\\w*)");
    private static final Pattern BARE_BUYER_Q_RE = p("\\b(?:реклам\\w*|пост\\w*|канал\\w*|чат\\w*|размещ\\w*|закреп\\w*|стоит|цен\\w*)\\b");

    private static final Pattern[] BUYER_PATTERNS = {
            p("\\bпочем\\b"), p("\\bцен[ау]\\b"), p("\\bактуально\\b"), p("\\bсвободн\\w*\\b"),
            p("\\bстат[уа]\\b"), p("\\bстатистик[ау]\\b"), p("\\bохват\\w*\\b"), p("\\bчекни\\s+лс\\b"),
            p("\\bответь(?:те)?\\s+в\\s+лс\\b"), p("\\bкуплю\\s+рекламу\\b"), p("\\bхочу\\s+купить\\b"),
            p("\\bпрода(?:шь|ешь|ете)\\b"), p("\\bсколько\\s+стоит\\b"),
            p("\\bможно\\s+(?:купить|взять|разместить|заказать)\\b"), p("\\b(?:место\\s+есть|есть\\s+место)\\b"),
            p("\\bзакреп\\w*\\b"), p("\\bслот\\w*\\b")
    };

    private static final String[] COUNTRY_FLAGS = {
            "🇺🇸", "🇮🇳", "🇮🇩", "🇨🇴", "🇲🇲", "🇧🇩", "🇧🇷", "🇨🇦", "🇲🇽", "🇹🇷", "🇨🇱", "🇿🇦",
            "🇷🇺", "🇺🇦", "🇰🇿", "🇧🇾", "🇺🇿", "🇬🇧", "🇩🇪", "🇵🇭", "🇻🇳", "🇳🇬", "🇵🇰", "🇪🇬"
    };

    public static final class NormalizedResult {
        public final String normalized;
        public final Set<String> flags;

        public NormalizedResult(String normalized, Set<String> flags) {
            this.normalized = normalized;
            this.flags = Collections.unmodifiableSet(flags);
        }
    }

    public static final class MentionTarget {
        public final long targetUserId;
        public final String targetUrl;
        public final int offset;
        public final int length;

        public MentionTarget(long targetUserId, String targetUrl, int offset, int length) {
            this.targetUserId = targetUserId;
            this.targetUrl = targetUrl == null ? "" : targetUrl;
            this.offset = offset;
            this.length = length;
        }
    }

    public static final class SpamReport {
        public final int score;
        public final boolean isSpam;
        public final boolean shouldAutoRead;
        public final boolean isHardSpam;
        public final boolean isExplicitAd;
        public final boolean isLead;
        public final String primaryTrigger;
        public final List<String> factors;
        public final Set<String> obfuscationFlags;
        public final String normalizedText;

        public SpamReport(int score, boolean isSpam, boolean shouldAutoRead, boolean isHardSpam,
                          boolean isLead, String primaryTrigger, List<String> factors,
                          Set<String> obfuscationFlags, String normalizedText) {
            this(score, isSpam, shouldAutoRead, isHardSpam, false, isLead,
                    primaryTrigger, factors, obfuscationFlags, normalizedText);
        }

        public SpamReport(int score, boolean isSpam, boolean shouldAutoRead, boolean isHardSpam,
                          boolean isExplicitAd, boolean isLead, String primaryTrigger, List<String> factors,
                          Set<String> obfuscationFlags, String normalizedText) {
            this.score = score;
            this.isSpam = isSpam;
            this.shouldAutoRead = shouldAutoRead;
            this.isHardSpam = isHardSpam;
            this.isExplicitAd = isExplicitAd;
            this.isLead = isLead;
            this.primaryTrigger = primaryTrigger;
            this.factors = Collections.unmodifiableList(factors);
            this.obfuscationFlags = Collections.unmodifiableSet(obfuscationFlags);
            this.normalizedText = normalizedText;
        }

        public String formatDiagnostic(long senderId, String pingKind, boolean muteActive) {
            StringBuilder sb = new StringBuilder();
            sb.append("Реклама: ").append(shouldAutoRead || isSpam ? "да" : "нет")
                    .append("; балл: ").append(score);
            if (isLead) sb.append(" (живой лид / вопрос покупателя)");
            sb.append("\nФакторы: ");
            if (factors.isEmpty()) {
                sb.append("нет");
            } else {
                int lim = Math.min(8, factors.size());
                for (int i = 0; i < lim; i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(factors.get(i));
                }
            }
            if (!obfuscationFlags.isEmpty()) {
                sb.append("\nМаскировка: ").append(String.join(", ", obfuscationFlags));
            }
            sb.append("\nОтправитель: ").append(senderId);
            sb.append("\nАдресный пинг: ").append(pingKind != null ? pingKind : "нет");
            sb.append("; Мьют активен: ").append(muteActive ? "да" : "нет");
            return sb.toString();
        }
    }

    private static final class SenderState {
        final long windowStart;
        int score;
        int messages;

        SenderState(long windowStart) {
            this.windowStart = windowStart;
        }
    }

    private static final class ReputationEntry {
        long lastSeenMs;
        int hitCount;
        final Set<Long> groups = new HashSet<>(4);
    }

    private static final class TemplateEntry {
        long lastSeenMs;
        boolean knownSpam;
        final Set<Long> senders = new HashSet<>(4);
        final Set<Long> dialogs = new HashSet<>(4);
    }

    private static final ConcurrentHashMap<Long, SenderState> senders = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, ReputationEntry> senderReputation = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, TemplateEntry> templateFingerprints = new ConcurrentHashMap<>();

    private ColgramSpamGuard() {}

    /**
     * Translates Unicode \b, \B, \w, \W into ART ICU4C-safe lookarounds / \p{L} classes so we
     * never rely on the JDK unicode-character-class regex flag (unsupported on Android ART ICU).
     */
    static String toArtSafeUnicodeRegex(String regex) {
        if (regex == null || regex.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(regex.length() + 32);
        boolean inClass = false;
        for (int i = 0, n = regex.length(); i < n; i++) {
            char c = regex.charAt(i);
            if (c == '\\' && i + 1 < n) {
                char next = regex.charAt(i + 1);
                if (!inClass && next == 'b') {
                    sb.append("(?:(?<=[\\p{L}0-9_])(?![\\p{L}0-9_])|(?<![\\p{L}0-9_])(?=[\\p{L}0-9_]))");
                    i++;
                    continue;
                }
                if (!inClass && next == 'B') {
                    sb.append("(?:(?<=[\\p{L}0-9_])(?=[\\p{L}0-9_])|(?<![\\p{L}0-9_])(?![\\p{L}0-9_]))");
                    i++;
                    continue;
                }
                if (next == 'w') {
                    sb.append(inClass ? "\\p{L}0-9_" : "[\\p{L}0-9_]");
                    i++;
                    continue;
                }
                if (next == 'W') {
                    sb.append(inClass ? "^\\p{L}0-9_" : "[^\\p{L}0-9_]");
                    i++;
                    continue;
                }
                sb.append(c).append(next);
                i++;
                continue;
            }
            if (c == '[') inClass = true;
            else if (c == ']') inClass = false;
            sb.append(c);
        }
        return sb.toString();
    }

    private static Pattern p(String regex) {
        return Pattern.compile(toArtSafeUnicodeRegex(regex), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    public static boolean hasInvisibleGhostChars(String text) {
        return text != null && INVISIBLE_RE.matcher(text).find();
    }

    /**
     * Checks whether a code point at {@code idx} belongs to an emoji/pictograph symbol
     * (so normal emoji ZWJ sequences like 👨‍👩‍👧‍👦 and VS16 hearts like ❤️ do not false-positive).
     */
    private static boolean isEmojiBaseCodePoint(int cp) {
        return (cp >= 0x203C && cp <= 0x3299)
                || (cp >= 0x1F000 && cp <= 0x1FAFF)
                || (cp >= 0x2600 && cp <= 0x27BF);
    }

    /**
     * Returns true if {@code text} contains strict ghost characters OR suspicious ZWJ/variation-selector
     * characters that are NOT part of a legitimate emoji sequence (e.g. attached to letters/spaces/start/end).
     */
    public static boolean hasStrictOrSuspiciousGhostChars(String text) {
        if (text == null || text.isEmpty()) return false;
        if (STRICT_GHOST_RE.matcher(text).find()) return true;
        int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (cp == 0x200D) {
                int prevCp = i > 0 ? text.codePointBefore(i) : -1;
                int nextIdx = i + charCount;
                int nextCp = nextIdx < len ? text.codePointAt(nextIdx) : -1;
                boolean prevEmoji = prevCp >= 0 && (isEmojiBaseCodePoint(prevCp) || prevCp == 0xFE0F || prevCp == 0x20E3);
                boolean nextEmoji = nextCp >= 0 && isEmojiBaseCodePoint(nextCp);
                if (!prevEmoji || !nextEmoji) {
                    return true;
                }
            } else if (cp == 0xFE0E || cp == 0xFE0F) {
                int prevCp = i > 0 ? text.codePointBefore(i) : -1;
                int nextIdx = i + charCount;
                int nextCp = nextIdx < len ? text.codePointAt(nextIdx) : -1;
                boolean isKeycap = nextCp == 0x20E3
                        && ((prevCp >= '0' && prevCp <= '9') || prevCp == '#' || prevCp == '*');
                boolean isValidBase = prevCp >= 0
                        && (isEmojiBaseCodePoint(prevCp) || prevCp == 0x00A9 || prevCp == 0x00AE || isKeycap);
                if (!isValidBase) {
                    return true;
                }
            }
            i += charCount;
        }
        return false;
    }

    /** Returns true if a {@code TextUrl} points to a Telegram user profile ({@code tg://user?id=}, {@code tg://openmessage?user_id=}, {@code t.me/@id<uid>}, or {@code tg://resolve?domain=}). */
    public static boolean isUserMentionUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        String low = url.toLowerCase(Locale.ROOT);
        return TG_USER_URL_RE.matcher(low).find();
    }

    /** Extracts a normalized Telegram username/domain from {@code tg://resolve?domain=} or {@code t.me/<username>} URLs, or empty string. */
    public static String extractDomainFromUrl(String url) {
        if (url == null || url.isEmpty()) return "";
        Matcher dm = TG_RESOLVE_DOMAIN_RE.matcher(url.toLowerCase(Locale.ROOT));
        if (!dm.find()) return "";
        String dom = dm.group(1) != null ? dm.group(1) : dm.group(2);
        if (dom == null || dom.isEmpty() || RESERVED_TG_PATHS.contains(dom)) return "";
        return dom;
    }

    /** Returns true if {@code url} is a {@code tg://resolve?domain=} or {@code t.me/<ownUsername>} link targeting one of {@code ownUsernames}. */
    public static boolean isSelfDomainUrl(String url, Collection<String> ownUsernames) {
        if (url == null || url.isEmpty() || ownUsernames == null || ownUsernames.isEmpty()) return false;
        String dom = extractDomainFromUrl(url);
        if (dom.isEmpty()) return false;
        for (String u : ownUsernames) {
            if (u == null) continue;
            String clean = u.trim().toLowerCase(Locale.ROOT);
            if (clean.startsWith("@")) clean = clean.substring(1);
            if (!clean.isEmpty() && clean.equals(dom)) return true;
        }
        return false;
    }

    /** Extracts the numeric user ID from a Telegram user-mention URL, or {@code 0L} if absent. */
    public static long extractUserIdFromUrl(String url) {
        if (url == null || url.isEmpty()) return 0L;
        Matcher um = TG_USER_URL_RE.matcher(url.toLowerCase(Locale.ROOT));
        if (!um.find()) return 0L;
        for (int g = 1; g <= 3; g++) {
            String val = um.group(g);
            if (val != null && !val.isEmpty()) {
                try {
                    return Long.parseLong(val);
                } catch (NumberFormatException ignored) {
                    return 0L;
                }
            }
        }
        return 0L;
    }

    /** Returns true if a mention-entity slice has no visible letter or digit (e.g. spaces/NBSP/ZWJ/punctuation/emoji only). */
    public static boolean isBlankOrInvisibleMentionSlice(String slice) {
        if (slice == null || slice.isEmpty()) return true;
        if (hasInvisibleGhostChars(slice)) return true;
        if (slice.indexOf('\u200d') >= 0) return true;
        return !HAS_LETTER_RE.matcher(slice).find() && !HAS_DIGIT_RE.matcher(slice).find();
    }

    private static boolean isUsernameCharAscii(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
    }

    /** Checks whether {@code text} contains a visible {@code @username} matching any of {@code ownUsernames}. */
    public static boolean hasVisibleSelfUsername(String text, Collection<String> ownUsernames) {
        if (text == null || text.isEmpty() || ownUsernames == null || ownUsernames.isEmpty()) {
            return false;
        }
        String low = text.toLowerCase(Locale.ROOT);
        for (String cand : ownUsernames) {
            if (cand == null) continue;
            String clean = cand.trim().toLowerCase(Locale.ROOT);
            if (clean.startsWith("@")) clean = clean.substring(1);
            if (clean.isEmpty()) continue;
            String needle = "@" + clean;
            int idx = low.indexOf(needle);
            while (idx >= 0) {
                boolean leftOk = idx == 0 || !isUsernameCharAscii(low.charAt(idx - 1));
                int end = idx + needle.length();
                boolean rightOk = end >= low.length() || !isUsernameCharAscii(low.charAt(end));
                if (leftOk && rightOk) {
                    return true;
                }
                idx = low.indexOf(needle, idx + 1);
            }
        }
        return false;
    }

    /**
     * Unified group mention classifier: distinguishes genuine replies/visible mentions from
     * stealth hidden-entity pings ({@link #PING_STEALTH}) and phantom server-flagged mentions
     * ({@link #PING_PHANTOM}, where {@code serverMentioned == true} yet there is neither a reply
     * to self nor any visible {@code @username}/name mention of self).
     */
    public static String classifyGroupMention(String text,
                                              List<MentionTarget> entities,
                                              boolean serverMentioned,
                                              int replyState,
                                              long selfUserId,
                                              Collection<String> ownUsernames,
                                              Collection<String> ownLabels) {
        String safeText = text == null ? "" : text;
        String entKind = classifyEntityPing(safeText, entities, selfUserId, ownLabels, ownUsernames);
        if (PING_STEALTH.equals(entKind)) {
            return PING_STEALTH;
        }
        if (entKind != null) {
            return entKind;
        }
        if (hasVisibleSelfUsername(safeText, ownUsernames)) {
            return PING_USERNAME;
        }
        if (replyState == REPLY_TO_SELF) {
            return PING_REPLY;
        }
        if (replyState == REPLY_UNCACHED_SAME_CHAT) {
            if (serverMentioned) {
                return hasStrictOrSuspiciousGhostChars(safeText) ? PING_STEALTH : PING_UNCACHED_REPLY;
            }
            return null;
        }
        if (serverMentioned) {
            return hasStrictOrSuspiciousGhostChars(safeText) ? PING_STEALTH : PING_PHANTOM;
        }
        return null;
    }

    public static boolean isPhantomOrStealthPing(String pingKind) {
        return PING_PHANTOM.equals(pingKind) || PING_STEALTH.equals(pingKind);
    }

    private static boolean isBenignLayoutFormatCodePoint(int cp) {
        return cp == 0x200E || cp == 0x200F || cp == 0x2800 || cp == 0xFEFF;
    }

    private static boolean hasHardInvisibleObfuscation(String raw) {
        if (raw == null || raw.isEmpty()) return false;
        int len = raw.length();
        for (int i = 0; i < len; ) {
            int cp = raw.codePointAt(i);
            int cc = Character.charCount(cp);
            if (isStrictGhostCodePoint(cp) && !isBenignLayoutFormatCodePoint(cp)) {
                return true;
            }
            if (cp == 0x200D) {
                int prevCp = i > 0 ? raw.codePointBefore(i) : -1;
                int nextIdx = i + cc;
                int nextCp = nextIdx < len ? raw.codePointAt(nextIdx) : -1;
                boolean prevEmoji = prevCp >= 0 && (isEmojiBaseCodePoint(prevCp) || prevCp == 0xFE0F || prevCp == 0x20E3);
                boolean nextEmoji = nextCp >= 0 && isEmojiBaseCodePoint(nextCp);
                if (!prevEmoji || !nextEmoji) return true;
            } else if (cp == 0xFE0E || cp == 0xFE0F) {
                int prevCp = i > 0 ? raw.codePointBefore(i) : -1;
                int nextIdx = i + cc;
                int nextCp = nextIdx < len ? raw.codePointAt(nextIdx) : -1;
                boolean isKeycap = nextCp == 0x20E3
                        && ((prevCp >= '0' && prevCp <= '9') || prevCp == '#' || prevCp == '*');
                boolean isValidBase = prevCp >= 0
                        && (isEmojiBaseCodePoint(prevCp) || prevCp == 0x00A9 || prevCp == 0x00AE || isKeycap);
                if (!isValidBase) return true;
            }
            i += cc;
        }
        return false;
    }

    private static boolean isStrictGhostCodePoint(int cp) {
        return cp == 0x00AD || cp == 0x034F || cp == 0x061C
                || cp == 0x17B4 || cp == 0x17B5
                || (cp >= 0x180B && cp <= 0x180E)
                || cp == 0x200B || cp == 0x200C || cp == 0x200E || cp == 0x200F
                || (cp >= 0x202A && cp <= 0x202E)
                || (cp >= 0x2060 && cp <= 0x206F)
                || cp == 0x2800 || cp == 0x3164 || cp == 0x115F || cp == 0x1160
                || cp == 0xFEFF || cp == 0xFFA0
                || (cp >= 0xFFF9 && cp <= 0xFFFB)
                || (cp >= 0x1BCA0 && cp <= 0x1BCA3)
                || (cp >= 0xE0000 && cp <= 0xE007F)
                || (cp >= 0xE0100 && cp <= 0xE01EF);
    }

    private static boolean isUnicodeSpaceCodePoint(int cp) {
        return cp == 0x00A0 || (cp >= 0x2000 && cp <= 0x200A)
                || cp == 0x202F || cp == 0x205F || cp == 0x3000;
    }

    private static int foldSquaredOrCircledLatin(int cp) {
        if (cp >= 0x1F130 && cp <= 0x1F149) return 'a' + (cp - 0x1F130);
        if (cp >= 0x1F150 && cp <= 0x1F169) return 'a' + (cp - 0x1F150);
        if (cp >= 0x1F170 && cp <= 0x1F189) return 'a' + (cp - 0x1F170);
        if (cp >= 0x24B6 && cp <= 0x24CF) return 'a' + (cp - 0x24B6);
        if (cp >= 0x24D0 && cp <= 0x24E9) return 'a' + (cp - 0x24D0);
        return -1;
    }

    private static String stripInvisibleAndMarks(String raw, Set<String> flags) {
        int len = raw.length();
        StringBuilder sb = new StringBuilder(len);
        boolean strippedGhost = false;
        for (int i = 0; i < len; ) {
            int cp = raw.codePointAt(i);
            int cc = Character.charCount(cp);
            int squared = foldSquaredOrCircledLatin(cp);
            if (squared >= 0) {
                flags.add("fancy_font");
                sb.append((char) squared);
                i += cc;
                continue;
            }
            if (isUnicodeSpaceCodePoint(cp)) {
                sb.append(' ');
                i += cc;
                continue;
            }
            if (isStrictGhostCodePoint(cp)) {
                strippedGhost = true;
                i += cc;
                continue;
            }
            if (cp == 0x200D) {
                int prevCp = i > 0 ? raw.codePointBefore(i) : -1;
                int nextIdx = i + cc;
                int nextCp = nextIdx < len ? raw.codePointAt(nextIdx) : -1;
                boolean prevEmoji = prevCp >= 0 && (isEmojiBaseCodePoint(prevCp) || prevCp == 0xFE0F || prevCp == 0x20E3);
                boolean nextEmoji = nextCp >= 0 && isEmojiBaseCodePoint(nextCp);
                if (!prevEmoji || !nextEmoji) {
                    strippedGhost = true;
                    i += cc;
                    continue;
                }
            } else if (cp == 0xFE0E || cp == 0xFE0F) {
                int prevCp = i > 0 ? raw.codePointBefore(i) : -1;
                int nextIdx = i + cc;
                int nextCp = nextIdx < len ? raw.codePointAt(nextIdx) : -1;
                boolean isKeycap = nextCp == 0x20E3
                        && ((prevCp >= '0' && prevCp <= '9') || prevCp == '#' || prevCp == '*');
                boolean isValidBase = prevCp >= 0
                        && (isEmojiBaseCodePoint(prevCp) || prevCp == 0x00A9 || prevCp == 0x00AE || isKeycap);
                if (!isValidBase) {
                    strippedGhost = true;
                    i += cc;
                    continue;
                }
            }
            sb.appendCodePoint(cp);
            i += cc;
        }
        if (strippedGhost) {
            flags.add("invisible_obfuscation");
        }
        String pre = sb.toString();
        String nfd = Normalizer.normalize(pre, Normalizer.Form.NFD);
        StringBuilder noMarks = null;
        int strippedMarks = 0;
        for (int i = 0, n = nfd.length(); i < n; ) {
            int cp = nfd.codePointAt(i);
            int cc = Character.charCount(cp);
            int type = Character.getType(cp);
            // Preserve valid variation selectors (VS15/VS16) that survived ghost stripping and keycap U+20E3.
            if ((type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK)
                    && cp != 0x20E3 && cp != 0xFE0E && cp != 0xFE0F) {
                int prevCp = i > 0 ? nfd.codePointBefore(i) : -1;
                // Preserve Cyrillic й (и + U+0306) and ё (е + U+0308).
                boolean keepCyr = (prevCp == 0x0438 || prevCp == 0x0418) && cp == 0x0306
                        || (prevCp == 0x0435 || prevCp == 0x0415) && cp == 0x0308;
                if (!keepCyr) {
                    if (noMarks == null) {
                        noMarks = new StringBuilder(n);
                        noMarks.append(nfd, 0, i);
                    }
                    strippedMarks++;
                    i += cc;
                    continue;
                }
            }
            if (noMarks != null) noMarks.appendCodePoint(cp);
            i += cc;
        }
        if (noMarks != null && strippedMarks > 0) {
            if (strippedMarks >= 2 || (strippedMarks == 1 && !flags.contains("fancy_font"))) {
                flags.add("combining_diacritics");
            }
            return noMarks.toString();
        }
        return pre;
    }

    /** NFKC + invisible/diacritic stripping + spaced-letter collapse + lookalike homoglyph folding while keeping URLs/@handles intact. */
    public static NormalizedResult normalizeText(String raw) {
        return normalizeTextWithFlags(raw, classifyChars(raw));
    }

    private static NormalizedResult normalizeTextWithFlags(String raw, int cf) {
        if (raw == null || raw.isEmpty()) return new NormalizedResult("", Collections.emptySet());

        // Zero-alloc fast path for plain BMP single-script non-spaced text (100% bit-identical to full path).
        boolean plainBmp = (cf & (CF_NON_BMP | CF_FANCY_OR_COMPAT | CF_GREEK_OR_SMALLCAPS | CF_GHOST)) == 0;
        boolean mixedOrDigitCyr = (cf & CF_CYR) != 0 && (cf & (CF_LAT | CF_DIGIT | CF_GREEK_OR_SMALLCAPS)) != 0;
        if (plainBmp && (cf & (CF_SPACED_SEP | CF_SPACED_WS_CANDIDATE)) == 0 && !mixedOrDigitCyr) {
            String t = raw;
            if ((cf & CF_UPPER) != 0) {
                t = t.toLowerCase(Locale.ROOT);
            }
            if ((cf & CF_YO) != 0) {
                t = t.replace('ё', 'е');
            }
            return new NormalizedResult(t, Collections.emptySet());
        }

        Set<String> flags = new LinkedHashSet<>();
        if ((cf & (CF_NON_BMP | CF_FANCY_OR_COMPAT)) != 0) {
            for (int i = 0; i < raw.length(); ) {
                int cp = raw.codePointAt(i);
                for (int[] range : FANCY_RANGES) {
                    if (cp >= range[0] && cp <= range[1]) {
                        flags.add("fancy_font");
                        break;
                    }
                }
                i += Character.charCount(cp);
            }
            if (!flags.contains("fancy_font") && (cf & CF_GREEK_OR_SMALLCAPS) != 0
                    && PHONETIC_SMALLCAPS_RE.matcher(raw).find()) {
                flags.add("fancy_font");
            }
        }

        String t;
        if (plainBmp) {
            t = (cf & CF_UPPER) != 0 ? raw.toLowerCase(Locale.ROOT) : raw;
            if ((cf & CF_YO) != 0) {
                t = t.replace('ё', 'е');
            }
        } else {
            String cleaned = stripInvisibleAndMarks(raw, flags);
            t = Normalizer.normalize(cleaned, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replace('ё', 'е');
        }

        if (!plainBmp || (cf & CF_SPACED_SEP) != 0) {
            Matcher spacedM = SPACED_RE.matcher(t);
            if (spacedM.find()) {
                StringBuffer sb1 = new StringBuffer(t.length());
                do {
                    flags.add("spaced_letters");
                    spacedM.appendReplacement(sb1, Matcher.quoteReplacement(
                            SPACED_STRIP_RE.matcher(spacedM.group(0)).replaceAll("")));
                } while (spacedM.find());
                spacedM.appendTail(sb1);
                t = sb1.toString();
            }
        }

        if (!plainBmp || (cf & CF_SPACED_WS_CANDIDATE) != 0) {
            Matcher spacedWsM = SPACED_WS_RE.matcher(t);
            if (spacedWsM.find()) {
                StringBuffer sb2 = new StringBuffer(t.length());
                do {
                    flags.add("spaced_letters");
                    spacedWsM.appendReplacement(sb2, Matcher.quoteReplacement(spacedWsM.group(0).replace(" ", "")));
                } while (spacedWsM.find());
                spacedWsM.appendTail(sb2);
                t = sb2.toString();
            }
        }

        boolean hasCyrContext = plainBmp ? ((cf & CF_CYR) != 0) : CYR_RE.matcher(t).find();
        if (plainBmp && !mixedOrDigitCyr) {
            return new NormalizedResult(t, flags);
        }
        if ((cf & (CF_AT | CF_SLASH)) == 0 && plainBmp) {
            return new NormalizedResult(foldWords(t, flags, hasCyrContext), flags);
        }
        StringBuilder out = new StringBuilder(t.length());
        int pos = 0;
        Matcher maskM = MASK_RE.matcher(t);
        while (maskM.find()) {
            out.append(foldWords(t.substring(pos, maskM.start()), flags, hasCyrContext));
            out.append(maskM.group(0));
            pos = maskM.end();
        }
        out.append(foldWords(t.substring(pos), flags, hasCyrContext));
        return new NormalizedResult(out.toString(), flags);
    }

    private static String foldExtendedHomoglyphs(String word) {
        String base = ColgramNotificationFilter.foldHomoglyphs(word);
        StringBuilder sb = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            switch (c) {
                case 'd': c = 'д'; break;
                case '4': c = 'ч'; break;
                case '1': c = 'и'; break;
                case '\u0456': // Cyrillic і
                case '\u0457': // Cyrillic ї
                case '\u04cf': c = 'и'; break; // Cyrillic palochka ӏ
                case '\u0454': c = 'е'; break; // Cyrillic є
                case '\u0455': c = 'с'; break; // Cyrillic ѕ
                case '\u0458': c = 'й'; break; // Cyrillic ј
                case '\u04e9': c = 'о'; break; // Cyrillic ө
                case '\u04af':
                case '\u04b1': c = 'у'; break; // Cyrillic ү / ұ
                case '\u049b': c = 'к'; break; // Cyrillic қ
                case '\u0493': c = 'г'; break; // Cyrillic ғ
                case '\u04a3':
                case '\u04bb': c = 'н'; break; // Cyrillic ң / һ
                case '\u04d9': c = 'а'; break; // Cyrillic ә
                case '\u051d': c = 'ш'; break; // Cyrillic ԝ
                case '\u0501': c = 'д'; break; // Cyrillic ԁ
                case '\u03b1': c = 'а'; break; // Greek alpha
                case '\u03b2': c = 'в'; break; // Greek beta
                case '\u03b5': c = 'е'; break; // Greek epsilon
                case '\u03b7': c = 'н'; break; // Greek eta
                case '\u03b9': c = 'и'; break; // Greek iota
                case '\u03ba': c = 'к'; break; // Greek kappa
                case '\u03bc': c = 'м'; break; // Greek mu
                case '\u03bd': c = 'н'; break; // Greek nu
                case '\u03bf':
                case '\u03c3':
                case '\u03c2': c = 'о'; break; // Greek omicron / sigma / final sigma
                case '\u03c1': c = 'р'; break; // Greek rho
                case '\u03c4': c = 'т'; break; // Greek tau
                case '\u03c5': c = 'у'; break; // Greek upsilon
                case '\u03c7': c = 'х'; break; // Greek chi
                case '\u1d00': c = 'а'; break; // Small-cap A
                case '\u0299': c = 'в'; break; // Small-cap B
                case '\u1d04': c = 'с'; break; // Small-cap C
                case '\u1d05': c = 'д'; break; // Small-cap D
                case '\u1d07': c = 'е'; break; // Small-cap E
                case '\u0262':
                case '\u1d26': c = 'г'; break; // Small-cap G / Gamma
                case '\u029c': c = 'н'; break; // Small-cap H
                case '\u026a': c = 'и'; break; // Small-cap I
                case '\u1d0a': c = 'ј'; break; // Small-cap J
                case '\u1d0b': c = 'к'; break; // Small-cap K
                case '\u029f':
                case '\u1d2b': c = 'л'; break; // Small-cap L / El
                case '\u1d0d': c = 'м'; break; // Small-cap M
                case '\u0274': c = 'н'; break; // Small-cap N
                case '\u1d0f': c = 'о'; break; // Small-cap O
                case '\u1d18':
                case '\u0280':
                case '\u1d29': c = 'р'; break; // Small-cap P / R / Rho
                case '\u1d28': c = 'п'; break; // Small-cap Pi
                case '\u1d1b': c = 'т'; break; // Small-cap T
                case '\u1d1c':
                case '\u028f': c = 'у'; break; // Small-cap U / Y
                case '\u1d20': c = 'в'; break; // Small-cap V
                case '\u1d21': c = 'ш'; break; // Small-cap W
                case '\u1d22': c = 'з'; break; // Small-cap Z
                default: break;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String foldWords(String chunk, Set<String> flags, boolean hasCyrContext) {
        if (chunk.isEmpty()) return chunk;
        Matcher numO = NUMBER_CYR_O_RE.matcher(chunk);
        if (numO.find()) {
            StringBuffer numSb = new StringBuffer(chunk.length());
            do {
                flags.add("mixed_script");
                String prefix = numO.group(1) != null ? numO.group(1) : numO.group(3);
                String os = numO.group(2) != null ? numO.group(2) : numO.group(4);
                String zeros = os.length() == 3 ? "000" : "00";
                numO.appendReplacement(numSb, Matcher.quoteReplacement(prefix + zeros));
            } while (numO.find());
            numO.appendTail(numSb);
            chunk = numSb.toString();
        }
        int pureLatRuHits = 0;
        if (!hasCyrContext) {
            Matcher scanM = WORD_RE.matcher(chunk);
            while (scanM.find()) {
                String w = scanM.group();
                if (w.length() >= 3 && !SAFE_ENGLISH_HOMOGLYPH_WORDS.contains(w)
                        && HOMOGLYPH_LAT_ONLY_RE.matcher(w).matches()
                        && HOMOGLYPH_DECEPTIVE_CYR_RE.matcher(foldExtendedHomoglyphs(w)).matches()) {
                    pureLatRuHits++;
                }
            }
        }
        Matcher wm = WORD_RE.matcher(chunk);
        StringBuffer out = new StringBuffer(chunk.length());
        while (wm.find()) {
            String w = wm.group();
            String rep = w;
            boolean hasCyr = CYR_RE.matcher(w).find();
            boolean hasGreekOrSmallCaps = GREEK_OR_SMALLCAPS_RE.matcher(w).find();
            if (hasCyr && (LAT_RE.matcher(w).find() || hasGreekOrSmallCaps || CYR_DIGIT_MIX_RE.matcher(w).find())) {
                flags.add("mixed_script");
                rep = foldExtendedHomoglyphs(w);
            } else if (hasCyrContext && hasGreekOrSmallCaps) {
                flags.add("mixed_script");
                rep = foldExtendedHomoglyphs(w);
            } else if (w.length() >= 3 && HOMOGLYPH_LAT_ONLY_RE.matcher(w).matches()
                    && !SAFE_ENGLISH_HOMOGLYPH_WORDS.contains(w)) {
                String folded = foldExtendedHomoglyphs(w);
                if (HOMOGLYPH_DECEPTIVE_CYR_RE.matcher(folded).matches()
                        && (hasCyrContext || pureLatRuHits >= 2 || w.length() >= 5)) {
                    flags.add("mixed_script");
                    rep = folded;
                }
            }
            wm.appendReplacement(out, Matcher.quoteReplacement(rep));
        }
        wm.appendTail(out);
        return out.toString();
    }

    /** Safely slices a string by UTF-16 code-unit offset/length (Telegram TL entities). */
    public static String utf16Slice(String text, int offset, int length) {
        if (text == null || offset < 0 || length <= 0 || offset >= text.length()) return "";
        int end = Math.min(text.length(), offset + length);
        return text.substring(offset, end);
    }

    /**
     * Classifies whether mention entities perform a stealth ping (pointing to selfUserId under
     * emoji/space/unrelated text) or mass-mention spam (>= 3 distinct mentions or hidden non-alphanumeric tag).
     */
    public static String classifyEntityPing(String text, List<MentionTarget> entities,
                                            long selfUserId, Collection<String> ownLabels) {
        return classifyEntityPing(text, entities, selfUserId, ownLabels, Collections.emptyList());
    }

    public static String classifyEntityPing(String text, List<MentionTarget> entities,
                                            long selfUserId, Collection<String> ownLabels,
                                            Collection<String> ownUsernames) {
        if (entities == null || entities.isEmpty()) return null;
        Set<String> cleanOwn = new HashSet<>();
        if (ownLabels != null) {
            for (String l : ownLabels) {
                if (l == null) continue;
                String normFull = lettersOnly(l);
                if (!normFull.isEmpty()) cleanOwn.add(normFull);
                for (String part : l.trim().split("\\s+")) {
                    String np = lettersOnly(part);
                    if (np.length() >= 2) cleanOwn.add(np);
                }
            }
        }
        Set<String> cleanOwnUsers = new HashSet<>();
        if (ownUsernames != null) {
            for (String u : ownUsernames) {
                if (u == null) continue;
                String clean = u.trim().toLowerCase(Locale.ROOT);
                if (clean.startsWith("@")) clean = clean.substring(1);
                if (!clean.isEmpty()) cleanOwnUsers.add(clean);
            }
        }
        String kind = null;
        for (MentionTarget ent : entities) {
            long target = ent.targetUserId;
            if (target == 0 && !ent.targetUrl.isEmpty()) {
                target = extractUserIdFromUrl(ent.targetUrl);
            }
            boolean pointsToSelf = target != 0 && selfUserId != 0 && target == selfUserId;
            if (!pointsToSelf && !ent.targetUrl.isEmpty() && !cleanOwnUsers.isEmpty()) {
                String dom = extractDomainFromUrl(ent.targetUrl);
                if (!dom.isEmpty() && cleanOwnUsers.contains(dom)) {
                    pointsToSelf = true;
                }
            }
            if (pointsToSelf) {
                if (ent.length <= 0) {
                    return PING_STEALTH;
                }
                String rawSlice = utf16Slice(text, ent.offset, ent.length);
                String trimmed = rawSlice.trim();
                if (trimmed.length() <= 1 || isBlankOrInvisibleMentionSlice(rawSlice)) {
                    return PING_STEALTH;
                }
                String rawNoAt = (trimmed.startsWith("@") ? trimmed.substring(1) : trimmed).toLowerCase(Locale.ROOT);
                String label = lettersOnly(rawSlice);
                if ((label.isEmpty() || label.length() < 2) && !cleanOwnUsers.contains(rawNoAt)) {
                    return PING_STEALTH;
                }
                boolean matchesSelf = !cleanOwnUsers.isEmpty() && cleanOwnUsers.contains(rawNoAt);
                String[] rawTokens = trimmed.split("\\s+");
                if (!matchesSelf) {
                    for (String own : cleanOwn) {
                        if (label.equals(own)) {
                            matchesSelf = true;
                            break;
                        }
                        if (own.length() >= 4 && label.equals("@" + own)) {
                            matchesSelf = true;
                            break;
                        }
                        // Require own.length() >= 3 for bare word-token matching (exact full match only when length == 2).
                        if (own.length() < 3) {
                            continue;
                        }
                        for (String rt : rawTokens) {
                            String tok = lettersOnly(rt);
                            if (tok.isEmpty()) continue;
                            if (tok.equals(own)) {
                                matchesSelf = true;
                                break;
                            }
                            if ((own.length() >= 4 && tok.startsWith(own) && isAllowedNameSuffix(tok.substring(own.length())))
                                    || (tok.length() >= 5 && tok.length() * 2 >= own.length() && own.startsWith(tok))) {
                                matchesSelf = true;
                                break;
                            }
                        }
                        if (matchesSelf) break;
                    }
                }
                if (!matchesSelf) return PING_STEALTH;
                kind = trimmed.startsWith("@") ? PING_USERNAME : PING_NAME;
            }
        }
        return kind;
    }

    public static final class MentionAnalysis {
        public final boolean isHardMassOrHidden;
        public final int distinctUserMentions;
        public final int totalMentions;
        public final boolean hasOverlap;
        public final int additiveScore;
        public final boolean hasHidden;

        public MentionAnalysis(boolean isHardMassOrHidden, int distinctUserMentions,
                               int totalMentions, boolean hasOverlap, int additiveScore) {
            this(isHardMassOrHidden, distinctUserMentions, totalMentions, hasOverlap, additiveScore, isHardMassOrHidden);
        }

        public MentionAnalysis(boolean isHardMassOrHidden, int distinctUserMentions,
                               int totalMentions, boolean hasOverlap, int additiveScore, boolean hasHidden) {
            this.isHardMassOrHidden = isHardMassOrHidden;
            this.distinctUserMentions = distinctUserMentions;
            this.totalMentions = totalMentions;
            this.hasOverlap = hasOverlap;
            this.additiveScore = additiveScore;
            this.hasHidden = hasHidden;
        }
    }

    public static MentionAnalysis analyzeMentionEntities(String text, List<MentionTarget> entities) {
        if (text != null && MASS_MENTION_TAG_RE.matcher(text).find()) {
            return new MentionAnalysis(true, 0, 1, false, 0, true);
        }
        if (entities == null || entities.isEmpty()) {
            return new MentionAnalysis(false, 0, 0, false, 0, false);
        }
        int totalMentions = 0;
        Set<Long> distinctUsers = new HashSet<>();
        Set<String> distinctTextHandles = new HashSet<>();
        int anonymousUserMentions = 0;
        boolean hasHidden = false;
        boolean hasOverlap = false;
        int[][] spans = new int[entities.size()][2];
        int spanCount = 0;
        for (MentionTarget ent : entities) {
            boolean isUserRef = ent.targetUserId != 0 || isUserMentionUrl(ent.targetUrl);
            String slice = utf16Slice(text, ent.offset, ent.length);
            if (isUserRef) {
                long uid = ent.targetUserId != 0 ? ent.targetUserId : extractUserIdFromUrl(ent.targetUrl);
                if (uid != 0L) distinctUsers.add(uid);
                else {
                    String dom = extractDomainFromUrl(ent.targetUrl);
                    if (!dom.isEmpty()) distinctTextHandles.add("@" + dom);
                    else anonymousUserMentions++;
                }
                totalMentions++;
                String trimmed = slice.trim();
                if (ent.length <= 0 || trimmed.length() <= 1 || isBlankOrInvisibleMentionSlice(slice)) {
                    hasHidden = true;
                }
                int start = Math.max(0, ent.offset);
                int end = start + Math.max(0, ent.length);
                for (int si = 0; si < spanCount; si++) {
                    if (start < spans[si][1] && end > spans[si][0]) {
                        hasOverlap = true;
                    }
                }
                if (spanCount < spans.length) {
                    spans[spanCount][0] = start;
                    spans[spanCount][1] = end;
                    spanCount++;
                }
            } else if (ent.targetUrl.isEmpty()) {
                totalMentions++;
                String lowSlice = slice.trim().toLowerCase(Locale.ROOT);
                if (lowSlice.startsWith("@") && lowSlice.length() >= 3) {
                    distinctTextHandles.add(lowSlice);
                }
            }
        }
        int distinctCount = distinctUsers.size() + anonymousUserMentions + distinctTextHandles.size();
        boolean hard = hasHidden || hasOverlap || distinctCount >= 4 || totalMentions >= 5;
        int additive = (!hard && (distinctCount >= 2 || totalMentions >= 3)) ? 45 : 0;
        return new MentionAnalysis(hard, distinctCount, totalMentions, hasOverlap, additive, hasHidden);
    }

    public static boolean hasHiddenOrMassMentionEntity(String text, List<MentionTarget> entities) {
        return analyzeMentionEntities(text, entities).isHardMassOrHidden;
    }

    public static boolean isGenuineBuyerQuestion(String text, Collection<String> ownUsernames) {
        if (text == null || text.isEmpty()) return false;
        if (hasStrictOrSuspiciousGhostChars(text)) return false;
        NormalizedResult nr = normalizeText(text);
        String clean = nr.normalized.trim();
        if (clean.length() >= 220 || !nr.flags.isEmpty()) return false;
        if (ROUTING_RE.matcher(clean).find() || EMOJI_ROUTING_RE.matcher(clean).find()) return false;

        Set<String> own = new HashSet<>();
        if (ownUsernames != null) {
            for (String u : ownUsernames) {
                if (u != null) own.add(u.toLowerCase(Locale.ROOT).replace("@", ""));
            }
        }
        Matcher hm = HANDLE_RE.matcher(clean);
        while (hm.find()) {
            if (!own.contains(hm.group(1).toLowerCase(Locale.ROOT))) return false;
        }
        if (clean.indexOf('@') >= 0 && (clean.indexOf('/') >= 0 || clean.indexOf('|') >= 0
                || clean.indexOf('\u00d7') >= 0 || clean.indexOf('\u2715') >= 0
                || clean.indexOf('\u2022') >= 0 || clean.indexOf(',') >= 0)) {
            Matcher pairM = CYR_HANDLE_PAIR_RE.matcher(clean);
            while (pairM.find()) {
                Matcher uh = UNICODE_HANDLE_RE.matcher(pairM.group(0));
                while (uh.find()) {
                    if (!own.contains(uh.group(1).toLowerCase(Locale.ROOT))) return false;
                }
            }
        }
        if (LINK_RE.matcher(clean).find()) return false;
        if (countCountryFlags(text) >= 2) return false;

        String prose = MASK_RE.matcher(clean).replaceAll(" ");
        if (SELLER_ASK_RE.matcher(prose).find()) return false;

        boolean buyerPurchase = BUYER_PURCHASE_RE.matcher(prose).find();
        String withoutBuyer = BUYER_PURCHASE_RE.matcher(prose).replaceAll(" ");
        if (SALE_VERB_RE.matcher(withoutBuyer).find()) return false;

        Set<String> hitTopics = new HashSet<>();
        for (LexiconRule rule : SPAM_LEXICON) {
            if (rule.pattern.matcher(prose).find()) hitTopics.add(rule.label);
        }
        if (countDistinctMatches(CARRIER_RE, prose) >= 2) hitTopics.add("carriers");
        if (hitTopics.size() >= 2) return false;
        if (!buyerPurchase) {
            for (String t : hitTopics) {
                if (BUYER_BLOCKING_TOPICS.contains(t)
                        && !"stars".equals(t) && !"crypto".equals(t)
                        && !"tg_goods".equals(t) && !"nft_gifts".equals(t)) {
                    return false;
                }
            }
        }
        boolean hasQ = clean.contains("?");
        boolean hasTrigger = buyerPurchase;
        if (!hasTrigger) {
            for (Pattern p : BUYER_PATTERNS) {
                if (p.matcher(prose).find()) {
                    hasTrigger = true;
                    break;
                }
            }
        }
        if (hasTrigger && (hasQ || clean.length() < 120)) return true;
        return hasQ && clean.length() < 120 && hitTopics.isEmpty() && BARE_BUYER_Q_RE.matcher(clean).find();
    }

    public static SpamReport diagnose(String rawText) {
        return diagnose(rawText, "", null, false, false, false, false, false, Collections.emptyList(), false, false);
    }

    public static SpamReport diagnose(String rawText, String metadata, String pingKind, boolean isPing,
                                      boolean viaBot, boolean visualMedia, boolean hiddenOrMassEntity,
                                      boolean isLeadCheckAllowed, Collection<String> ownUsernames) {
        return diagnose(rawText, metadata, pingKind, isPing, viaBot, visualMedia, hiddenOrMassEntity,
                isLeadCheckAllowed, ownUsernames, false, false);
    }

    public static SpamReport diagnose(String rawText, String metadata, String pingKind, boolean isPing,
                                      boolean viaBot, boolean visualMedia, boolean hiddenOrMassEntity,
                                      boolean isLeadCheckAllowed, Collection<String> ownUsernames,
                                      boolean hasInlineUrlButtons, boolean isForwardedFromChannel) {
        return diagnose(rawText, metadata, pingKind, isPing, viaBot, visualMedia, hiddenOrMassEntity,
                isLeadCheckAllowed, ownUsernames, hasInlineUrlButtons, isForwardedFromChannel, 0, false);
    }

    public static final int TINY_NON_PING_FAST_SKIP_LEN = 15;
    private static final SpamReport SHORT_CLEAN_FAST_REPORT = new SpamReport(
            0, false, false, false, false, false, "short_clean_fast_path",
            Collections.emptyList(), Collections.emptySet(), "");

    /**
     * Fast-path filter for tiny non-ping messages (< 15 chars) without links, mentions,
     * ad disclosures, inline URL buttons, or extra metadata. Avoids NFKC + 35+ regex passes
     * on ordinary short group chatter ("ок", "привет", "спасибо").
     */
    public static boolean isTinyCleanFastSkip(String text, String meta, String pingKind, boolean isPing,
                                              boolean hiddenOrMassEntity, boolean hasInlineUrlButtons,
                                              boolean hasUrlEntity) {
        if (isPing || hiddenOrMassEntity || hasInlineUrlButtons || hasUrlEntity
                || PING_STEALTH.equals(pingKind) || PING_PHANTOM.equals(pingKind)) {
            return false;
        }
        if (meta != null && !meta.isEmpty()) {
            return false;
        }
        if (text == null || text.isEmpty()) {
            return true;
        }
        if (text.length() >= TINY_NON_PING_FAST_SKIP_LEN) {
            return false;
        }
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if (c == '@' || c == '#' || c == '/' || c == ':' || c == '=') {
                return false;
            }
        }
        if (text.length() >= 7) {
            String low = text.toLowerCase(Locale.ROOT);
            if (low.contains("реклам") || low.contains("рассылк")) {
                return false;
            }
        }
        return true;
    }

    public static SpamReport diagnose(String rawText, String metadata, String pingKind, boolean isPing,
                                      boolean viaBot, boolean visualMedia, boolean hiddenOrMassEntity,
                                      boolean isLeadCheckAllowed, Collection<String> ownUsernames,
                                      boolean hasInlineUrlButtons, boolean isForwardedFromChannel,
                                      int customEmojiCount, boolean hasUrlEntity) {
        return diagnose(rawText, metadata, pingKind, isPing, viaBot, visualMedia, hiddenOrMassEntity,
                isLeadCheckAllowed, ownUsernames, hasInlineUrlButtons, isForwardedFromChannel,
                customEmojiCount, hasUrlEntity, false, Collections.emptyList());
    }

    public static SpamReport diagnose(String rawText, String metadata, String pingKind, boolean isPing,
                                      boolean viaBot, boolean visualMedia, boolean hiddenOrMassEntity,
                                      boolean isLeadCheckAllowed, Collection<String> ownUsernames,
                                      boolean hasInlineUrlButtons, boolean isForwardedFromChannel,
                                      int customEmojiCount, boolean hasUrlEntity,
                                      boolean isDeletedSender, Collection<String> entityBackedHandles) {
        return diagnose(rawText, metadata, pingKind, isPing, viaBot, visualMedia, hiddenOrMassEntity,
                isLeadCheckAllowed, ownUsernames, hasInlineUrlButtons, isForwardedFromChannel,
                customEmojiCount, hasUrlEntity, isDeletedSender, entityBackedHandles, 0, 0L, 0L);
    }

    public static SpamReport diagnoseNotificationText(String raw) {
        if (raw == null || raw.isEmpty()) return SHORT_CLEAN_FAST_REPORT;
        return diagnose(raw, "", null, false, false, false, false, false, Collections.emptyList(),
                false, false, 0, false, false, Collections.emptyList(), 0, 0L, 0L);
    }

    private static boolean matchesAnySignature(String lowText, String normalizedCombined, String lowMeta) {
        for (Pattern sig : SPAM_SIGNATURES) {
            if (!lowText.isEmpty() && sig.matcher(lowText).find()) return true;
            if (!normalizedCombined.isEmpty() && sig.matcher(normalizedCombined).find()) return true;
            if (!lowMeta.isEmpty() && sig.matcher(lowMeta).find()) return true;
        }
        return false;
    }

    private static boolean isEmojiHeavyPing(String text) {
        if (text == null || text.isEmpty()) return false;
        String stripped = HANDLE_STRIP_RE.matcher(text).replaceAll(" ");
        int emojiCount = 0;
        int alphaNumCount = 0;
        for (int i = 0, n = stripped.length(); i < n; ) {
            int cp = stripped.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0x200D || cp == 0xFE0E || cp == 0xFE0F || cp == 0x20E3 || (cp >= 0x1F3FB && cp <= 0x1F3FF)) {
                continue;
            }
            if (isEmojiBaseCodePoint(cp)) {
                emojiCount++;
            } else if (Character.isLetterOrDigit(cp)) {
                alphaNumCount++;
            }
        }
        return (emojiCount >= 1 && alphaNumCount == 0)
                || (emojiCount >= 3 && (alphaNumCount <= 12 || emojiCount * 2 >= alphaNumCount));
    }

    private static boolean isShortCallout(String text) {
        if (text == null || text.isEmpty()) return true;
        String stripped = NON_WORD_STRIP_RE.matcher(HANDLE_STRIP_RE.matcher(text).replaceAll(" ")).replaceAll("");
        return stripped.length() <= 20;
    }

    private static int countDistinctTextHandles(String text) {
        if (text == null || text.indexOf('@') < 0) return 0;
        Set<String> seen = new HashSet<>();
        Matcher m = UNICODE_HANDLE_RE.matcher(text);
        while (m.find()) {
            seen.add(m.group(1).toLowerCase(Locale.ROOT));
        }
        return seen.size();
    }

    public static SpamReport diagnose(String rawText, String metadata, String pingKind, boolean isPing,
                                      boolean viaBot, boolean visualMedia, boolean hiddenOrMassEntity,
                                      boolean isLeadCheckAllowed, Collection<String> ownUsernames,
                                      boolean hasInlineUrlButtons, boolean isForwardedFromChannel,
                                      int customEmojiCount, boolean hasUrlEntity,
                                      boolean isDeletedSender, Collection<String> entityBackedHandles,
                                      int extraContextScore, long senderId, long dialogId) {
        return diagnose(rawText, metadata, pingKind, isPing, viaBot, visualMedia, hiddenOrMassEntity,
                isLeadCheckAllowed, ownUsernames, hasInlineUrlButtons, isForwardedFromChannel,
                customEmojiCount, hasUrlEntity, isDeletedSender, entityBackedHandles,
                extraContextScore, senderId, dialogId, false, 0, 0,
                PING_REPLY.equals(pingKind) ? REPLY_TO_SELF : REPLY_NONE);
    }

    public static SpamReport diagnose(String rawText, String metadata, String pingKind, boolean isPing,
                                      boolean viaBot, boolean visualMedia, boolean hiddenOrMassEntity,
                                      boolean isLeadCheckAllowed, Collection<String> ownUsernames,
                                      boolean hasInlineUrlButtons, boolean isForwardedFromChannel,
                                      int customEmojiCount, boolean hasUrlEntity,
                                      boolean isDeletedSender, Collection<String> entityBackedHandles,
                                      int extraContextScore, long senderId, long dialogId,
                                      boolean isBotSender) {
        return diagnose(rawText, metadata, pingKind, isPing, viaBot, visualMedia, hiddenOrMassEntity,
                isLeadCheckAllowed, ownUsernames, hasInlineUrlButtons, isForwardedFromChannel,
                customEmojiCount, hasUrlEntity, isDeletedSender, entityBackedHandles,
                extraContextScore, senderId, dialogId, isBotSender, 0, 0,
                PING_REPLY.equals(pingKind) ? REPLY_TO_SELF : REPLY_NONE);
    }

    public static SpamReport diagnose(String rawText, String metadata, String pingKind, boolean isPing,
                                      boolean viaBot, boolean visualMedia, boolean hiddenOrMassEntity,
                                      boolean isLeadCheckAllowed, Collection<String> ownUsernames,
                                      boolean hasInlineUrlButtons, boolean isForwardedFromChannel,
                                      int customEmojiCount, boolean hasUrlEntity,
                                      boolean isDeletedSender, Collection<String> entityBackedHandles,
                                      int extraContextScore, long senderId, long dialogId,
                                      boolean isBotSender, int distinctUserMentions, int totalMentions,
                                      int replyState) {
        String text = rawText == null ? "" : rawText;
        String meta = metadata == null ? "" : metadata;
        if (!isDeletedSender && !isBotSender && extraContextScore == 0
                && (entityBackedHandles == null || entityBackedHandles.isEmpty())
                && isTinyCleanFastSkip(text, meta, pingKind, isPing, hiddenOrMassEntity, hasInlineUrlButtons, hasUrlEntity)) {
            return SHORT_CLEAN_FAST_REPORT;
        }
        String combinedInput = meta.isEmpty() ? text : (text + "\n" + meta);
        int cf = classifyChars(combinedInput);
        NormalizedResult combined = normalizeTextWithFlags(combinedInput, cf);
        int normCf = (cf & (CF_NON_BMP | CF_FANCY_OR_COMPAT)) == 0 ? cf : classifyChars(combined.normalized);
        List<String> factors = new ArrayList<>();

        if (AUTH_SAFE_RE.matcher(combined.normalized).find()) {
            return new SpamReport(0, false, false, false, false, false, "auth_safe",
                    Collections.singletonList("telegram_auth_code"), combined.flags, combined.normalized);
        }

        if (PING_STEALTH.equals(pingKind)) {
            return new SpamReport(100, true, true, true, false, false, "stealth_ping",
                    Collections.singletonList("hidden_mention_without_username_or_reply"),
                    combined.flags, combined.normalized);
        }
        if (viaBot && isPing) {
            return new SpamReport(100, true, true, true, false, false, "sent_via_inline_bot",
                    Collections.singletonList("inline_bot"), combined.flags, combined.normalized);
        }
        boolean hasInvisible = (cf & CF_GHOST) != 0 && hasStrictOrSuspiciousGhostChars(text);
        if (isPing && hasInvisible) {
            return new SpamReport(100, true, true, true, false, false, "invisible_ghost_ping",
                    Collections.singletonList("zero_width_ghost_chars"), combined.flags, combined.normalized);
        }
        if (hiddenOrMassEntity || (((cf & CF_AT) != 0 || (normCf & CF_AT) != 0)
                && (MASS_MENTION_TAG_RE.matcher(text).find() || MASS_MENTION_TAG_RE.matcher(combined.normalized).find()))) {
            return new SpamReport(100, true, true, true, false, false, "hidden_or_mass_entity",
                    Collections.singletonList("entity_ghost_or_mass_mention"), combined.flags, combined.normalized);
        }
        String lowText = text.toLowerCase(Locale.ROOT);
        String lowMeta = meta.isEmpty() ? "" : meta.toLowerCase(Locale.ROOT);
        boolean sigMatched = matchesAnySignature(lowText, combined.normalized, lowMeta);
        if (sigMatched) {
            return new SpamReport(100, true, true, true, false, false, "signature_match",
                    Collections.singletonList("autoposter_signature"), combined.flags, combined.normalized);
        }

        boolean matchesZazyvala = (normCf & CF_CYR) != 0
                && (ZAZYVALA_RE.matcher(combined.normalized).find() || ZAZYVALA_RE.matcher(lowText).find());
        boolean emojiHeavyPing = isPing && isEmojiHeavyPing(text);
        int effDistinctMentions = distinctUserMentions;
        int effTotalMentions = totalMentions;
        if (effDistinctMentions == 0 && effTotalMentions == 0 && (cf & CF_AT) != 0) {
            int fallbackHandles = countDistinctTextHandles(text);
            effDistinctMentions = fallbackHandles;
            effTotalMentions = fallbackHandles;
        }
        boolean isReplyToSelf = (replyState == REPLY_TO_SELF) || PING_REPLY.equals(pingKind);
        if (isPing && isBotSender && !isReplyToSelf
                && (effDistinctMentions >= 2 || effTotalMentions >= 2
                    || PING_PHANTOM.equals(pingKind) || PING_STEALTH.equals(pingKind)
                    || hasInvisible || matchesZazyvala || emojiHeavyPing)) {
            return new SpamReport(100, true, true, true, false, false, "zazyvala_bot_ping",
                    Collections.singletonList("bot_zazyvala_or_mass_ping"), combined.flags, combined.normalized);
        }
        if (isPing && effDistinctMentions >= 3) {
            return new SpamReport(100, true, true, true, false, false, "mass_mention_ping",
                    Collections.singletonList("mass_mention_" + effDistinctMentions + "_users"),
                    combined.flags, combined.normalized);
        }

        if (text.isEmpty() && meta.isEmpty() && !hasInlineUrlButtons) {
            return new SpamReport(0, false, false, false, false, false, "",
                    Collections.emptyList(), combined.flags, "");
        }

        boolean hasMaskCandidate = (normCf & (CF_AT | CF_SLASH)) != 0;
        String prose = hasMaskCandidate ? MASK_RE.matcher(combined.normalized).replaceAll(" ") : combined.normalized;
        String[] rawLines = (cf & CF_NEWLINE) != 0 ? text.split("\\r?\\n") : new String[]{text};
        List<String> lines = new ArrayList<>();
        for (String l : rawLines) {
            String trimmed = l.trim();
            if (!trimmed.isEmpty()) lines.add(trimmed);
        }

        int score = 0;
        boolean bypassDampeners = false;
        if (isPing && !isReplyToSelf) {
            boolean multiMention = effDistinctMentions >= 2 || effTotalMentions >= 2;
            if (multiMention && matchesZazyvala) {
                score += 55;
                bypassDampeners = true;
                factors.add("zazyvala_mass_ping(+55)");
            } else if (matchesZazyvala) {
                score += 30;
                bypassDampeners = true;
                factors.add("zazyvala_phrase(+30)");
            } else if (effDistinctMentions >= 2 && emojiHeavyPing) {
                score += 25;
                bypassDampeners = true;
                factors.add("emoji_mass_ping(+25)");
            } else if (effDistinctMentions >= 2 && isShortCallout(text)) {
                score += 15;
                bypassDampeners = true;
                factors.add("short_callout_mass_ping(+15)");
            }
        }
        boolean explicitAd = (normCf & (CF_HASH | CF_COLON_EQ | CF_CYR)) != 0
                && AD_DISCLOSURE_RE.matcher(combined.normalized).find();
        if (explicitAd) {
            score += 65;
            factors.add("ad_disclosure(+65)");
        }
        boolean coldAdOutreach = (normCf & CF_CYR) != 0
                && (COLD_AD_OUTREACH_RE.matcher(combined.normalized).find()
                    || COLD_AD_OUTREACH_RE.matcher(lowText).find());
        if (coldAdOutreach) {
            score += 70;
            factors.add("cold_ad_outreach(+70)");
        }
        boolean adPromoPhrase = (normCf & CF_CYR) != 0 && AD_PROMO_PHRASE_RE.matcher(prose).find();
        if (adPromoPhrase) {
            score += 35;
            factors.add("ad_promo_phrase(+35)");
        }
        if (combined.flags.contains("combining_diacritics")) { score += 25; factors.add("combining_diacritics(+25)"); }
        if (combined.flags.contains("mixed_script")) { score += 30; factors.add("lookalike_letters(+30)"); }
        if (combined.flags.contains("fancy_font")) { score += 25; factors.add("fancy_unicode_font(+25)"); }
        if (combined.flags.contains("spaced_letters")) { score += 25; factors.add("spaced_out_letters(+25)"); }
        final boolean hardInvisibleObf = combined.flags.contains("invisible_obfuscation")
                && hasHardInvisibleObfuscation(combinedInput);
        final boolean hasNonFormatObfFlag = combined.flags.contains("combining_diacritics")
                || combined.flags.contains("mixed_script")
                || combined.flags.contains("fancy_font")
                || combined.flags.contains("spaced_letters")
                || hardInvisibleObf;
        if (extraContextScore > 0) {
            score += extraContextScore;
            factors.add("extra_context(+" + extraContextScore + ")");
        }
        if (senderId != 0L && !hasRecentInteraction(senderId, System.currentTimeMillis())) {
            int repBonus = getSenderReputationBonus(senderId);
            if (repBonus > 0) {
                score += repBonus;
                factors.add("sender_reputation(+" + repBonus + ")");
            }
        }
        if (dialogId != 0L && combined.normalized.length() >= MIN_TEMPLATE_NORM_LEN) {
            long fp = computeTemplateFingerprint(combined.normalized);
            if (fp != 0L) {
                int tplBonus = recordAndScoreTemplate(fp, senderId, dialogId, false);
                if (tplBonus > 0) {
                    score += tplBonus;
                    factors.add("template_dup(+" + tplBonus + ")");
                }
            }
        }

        int topicPoints = 0;
        boolean strongTopic = false;
        boolean multiHitTopic = false;
        Set<String> topics = new HashSet<>();
        for (LexiconRule rule : SPAM_LEXICON) {
            if (!rule.mayMatch(prose)) continue;
            int hits = countDistinctMatches(rule.pattern, prose);
            if (hits == 0) continue;
            topics.add(rule.label);
            if (rule.strong) strongTopic = true;
            int extra = Math.min(10 * (hits - 1), 20);
            if (extra > 0) multiHitTopic = true;
            topicPoints += rule.points + extra;
            factors.add("topic_" + rule.label + "(+" + (rule.points + extra) + ")");
        }

        boolean hasSaleVerb = containsAnyStem(prose, SALE_VERB_STEMS)
                && SALE_VERB_RE.matcher(BUYER_PURCHASE_RE.matcher(prose).replaceAll(" ")).find();
        boolean hasSellerAsk = containsAnyStem(prose, SELLER_ASK_STEMS)
                && SELLER_ASK_RE.matcher(prose).find();

        List<String> foreignHandles = new ArrayList<>();
        if ((cf & CF_AT) != 0 || (normCf & CF_AT) != 0 || (entityBackedHandles != null && !entityBackedHandles.isEmpty())) {
            Set<String> own = new HashSet<>();
            if (ownUsernames != null) {
                for (String u : ownUsernames) {
                    if (u != null) own.add(u.toLowerCase(Locale.ROOT).replace("@", ""));
                }
            }
            Set<String> seenHandles = new LinkedHashSet<>();
            String handleSource = (cf & CF_AT) != 0 ? combinedInput : combined.normalized;
            Matcher hm = HANDLE_RE.matcher(handleSource);
            while (hm.find()) {
                String h = hm.group(1);
                String hLow = h.toLowerCase(Locale.ROOT);
                if (!own.contains(hLow) && seenHandles.add(hLow)) foreignHandles.add(h);
            }
            if ((cf & CF_SLASH) != 0 || handleSource.indexOf('|') >= 0
                    || handleSource.indexOf('\u00d7') >= 0 || handleSource.indexOf('\u2715') >= 0
                    || handleSource.indexOf('\u2022') >= 0 || handleSource.indexOf(',') >= 0
                    || (normCf & CF_CYR) != 0 || CYR_CHAR_RE.matcher(handleSource).find()) {
                Matcher pairM = CYR_HANDLE_PAIR_RE.matcher(handleSource);
                while (pairM.find()) {
                    Matcher uh = UNICODE_HANDLE_RE.matcher(pairM.group(0));
                    while (uh.find()) {
                        String h = uh.group(1);
                        String hLow = h.toLowerCase(Locale.ROOT);
                        if (!own.contains(hLow) && seenHandles.add(hLow)) foreignHandles.add(h);
                    }
                }
            }
            // Also scan normalized text when raw had CF_AT alongside fullwidth ＠/／/｜ markers (e.g. "@foo ＠bar／＠baz").
            if ((cf & CF_AT) != 0 && (cf & CF_FANCY_OR_COMPAT) != 0 && !combined.normalized.equals(combinedInput)) {
                Matcher normHm = HANDLE_RE.matcher(combined.normalized);
                while (normHm.find()) {
                    String h = normHm.group(1);
                    String hLow = h.toLowerCase(Locale.ROOT);
                    if (!own.contains(hLow) && seenHandles.add(hLow)) foreignHandles.add(h);
                }
                if ((normCf & CF_SLASH) != 0 || combined.normalized.indexOf('|') >= 0
                        || (normCf & CF_CYR) != 0) {
                    Matcher normPairM = CYR_HANDLE_PAIR_RE.matcher(combined.normalized);
                    while (normPairM.find()) {
                        Matcher uh = UNICODE_HANDLE_RE.matcher(normPairM.group(0));
                        while (uh.find()) {
                            String h = uh.group(1);
                            String hLow = h.toLowerCase(Locale.ROOT);
                            if (!own.contains(hLow) && seenHandles.add(hLow)) foreignHandles.add(h);
                        }
                    }
                }
            }
            if (entityBackedHandles != null && !entityBackedHandles.isEmpty()) {
                for (String eh : entityBackedHandles) {
                    if (eh == null) continue;
                    String cleanEh = eh.trim();
                    if (cleanEh.startsWith("@")) cleanEh = cleanEh.substring(1);
                    if (cleanEh.length() < 3) continue;
                    String ehLow = cleanEh.toLowerCase(Locale.ROOT);
                    if (!own.contains(ehLow) && seenHandles.add(ehLow)) foreignHandles.add(cleanEh);
                }
            }
        }

        boolean hasEmojiRouting = (normCf & CF_AT) != 0 && EMOJI_ROUTING_RE.matcher(combined.normalized).find();
        boolean hasTextRouting = (normCf & CF_AT) != 0 && !foreignHandles.isEmpty()
                && ROUTING_RE.matcher(combined.normalized).find();
        boolean hasDmCta = DM_CTA_RE.matcher(prose).find();
        boolean hasLinks = (normCf & CF_SLASH) != 0 && LINK_RE.matcher(combined.normalized).find();
        boolean hasBusinessDmLink = (normCf & CF_SLASH) != 0 && TG_BUSINESS_DM_LINK_RE.matcher(combined.normalized).find();
        boolean hasPrivateLink = (hasLinks && PRIVATE_LINK_RE.matcher(combined.normalized).find()) || hasBusinessDmLink;
        int priceCount = (normCf & CF_DIGIT) != 0 ? countMatches(PRICE_RE, prose) : 0;
        boolean sellerHeader = SELLER_HEADER_RE.matcher(prose).find();
        boolean contactSection = (hasLinks || !foreignHandles.isEmpty()) && CONTACT_SECTION_RE.matcher(prose).find();

        String[] normTextLines = combined.normalized.split("\\r?\\n", -1);
        int normLineLimit = meta.isEmpty() ? normTextLines.length : Math.min(normTextLines.length, rawLines.length);
        int catalogueRows = 0;
        if ((normCf & CF_DIGIT) != 0) {
            for (int i = 0; i < normLineLimit; i++) {
                String normLine = normTextLines[i].trim();
                // Guard CATALOG_PRICE_ROW_RE against quadratic backtracking on giant single lines.
                if (!normLine.isEmpty() && normLine.length() <= 512 && CATALOG_PRICE_ROW_RE.matcher(normLine).find()) catalogueRows++;
            }
        }
        boolean catalogueOffer = catalogueRows >= 2 && (hasSaleVerb || sellerHeader || contactSection);

        int carrierHits = countDistinctMatches(CARRIER_RE, prose);
        if (carrierHits >= 3 || (carrierHits >= 2 && (hasSaleVerb || sellerHeader || priceCount > 0 || hasDmCta || catalogueOffer || !topics.isEmpty()))) {
            topics.add("carriers");
            int extra = Math.min(10 * (carrierHits - 1), 20);
            if (extra > 0) multiHitTopic = true;
            topicPoints += 20 + extra;
            factors.add("topic_carriers(+" + (20 + extra) + ")");
        }

        topicPoints = Math.min(topicPoints, 60);
        score += topicPoints;
        if (topics.size() >= 2) multiHitTopic = true;

        if (hasSaleVerb) { score += 25; factors.add("sale_verb(+25)"); }
        if (hasSellerAsk) { score += 55; factors.add("seller_ask(+55)"); }

        boolean commercialCore = topicPoints > 0 || hasSaleVerb || hasSellerAsk || adPromoPhrase || explicitAd || coldAdOutreach;
        boolean adIntent = explicitAd || coldAdOutreach || adPromoPhrase || hasSaleVerb || hasSellerAsk
                || (hasDmCta && commercialCore) || hasEmojiRouting || hasTextRouting
                || hasPrivateLink || hasInlineUrlButtons || strongTopic || topics.size() >= 2;
        boolean formatSignalEligible = adIntent || isPing || !foreignHandles.isEmpty()
                || hasNonFormatObfFlag || priceCount > 0;
        // CG68: Hard invisible chars (ZWSP/ZWNJ/Unicode Tags/lone ZWJ/VS16/bidi controls) always add +35;
        // benign typography formatters (LRM/RLM/Braille spacer/BOM) only score when paired with ad/ping/obfuscation.
        if (hardInvisibleObf
                || (combined.flags.contains("invisible_obfuscation")
                    && (isPing || adIntent || commercialCore || !foreignHandles.isEmpty()
                        || hasInlineUrlButtons || hasNonFormatObfFlag))) {
            score += 35;
            factors.add("invisible_obfuscation(+35)");
        }
        if (hasEmojiRouting) { score += 30; factors.add("emoji_contact_routing(+30)"); }
        else if (hasTextRouting) { score += 25; factors.add("text_seller_routing(+25)"); }
        if (hasDmCta && commercialCore) { score += 20; factors.add("dm_call_to_action(+20)"); }

        if (hasLinks && (hasPrivateLink || adIntent || isPing || !foreignHandles.isEmpty() || hasInlineUrlButtons)) {
            int lp = hasPrivateLink ? 25 : 10;
            score += lp;
            factors.add("promo_links(+" + lp + ")");
        }
        if (hasBusinessDmLink && (commercialCore || hasDmCta || hasNonFormatObfFlag || isPing)) {
            score += 25;
            factors.add("tg_business_dm_link(+25)");
        }

        boolean hasPromo = PROMO_RE.matcher(prose).find();
        if (hasInlineUrlButtons) {
            boolean suspiciousButtons = commercialCore || hasLinks || hasPromo || hasDmCta || isForwardedFromChannel || score >= 15;
            int bp = suspiciousButtons ? 35 : 20;
            score += bp;
            factors.add("inline_url_buttons(+" + bp + ")");
        }
        if (isForwardedFromChannel && (commercialCore || hasLinks || hasInlineUrlButtons || hasPromo || hasDmCta)) {
            score += 25;
            factors.add("ad_channel_forward(+25)");
        }

        if ((normCf & CF_SLASH) != 0 && hasRepeatedDestinationAndJoin(combined.normalized, prose)) {
            score += 90;
            factors.add("repeated_invite_ad(+90)");
        }
        if (!foreignHandles.isEmpty() && commercialCore && !hasTextRouting && !hasEmojiRouting) {
            score += 15;
            factors.add("foreign_handle(+15)");
        }
        if (foreignHandles.size() >= 2) {
            score += 15;
            factors.add("multiple_usernames_" + foreignHandles.size() + "(+15)");
        }
        if (catalogueOffer) { score += 60; factors.add("seller_price_catalogue(+60)"); }
        if (contactSection && (commercialCore || catalogueOffer || sellerHeader)) {
            score += 25;
            factors.add("seller_contact_section(+25)");
        }
        if (priceCount >= 2) { score += 20; factors.add("price_list_" + priceCount + "(+20)"); }
        else if (priceCount > 0 && (topicPoints > 0 || hasSaleVerb)) { score += 10; factors.add("price(+10)"); }

        int flagCount = (cf & CF_NON_BMP) != 0 ? countCountryFlags(text) : 0;
        if (flagCount >= 3) { score += 35; factors.add("country_flags_" + flagCount + "(+35)"); }

        int banner = 0;
        int bullets = 0;
        for (String line : lines) {
            if (BANNER_RE.matcher(line).find()) banner++;
            if (CATALOG_BULLET_RE.matcher(line).find()) bullets++;
        }
        if (banner > 0 && formatSignalEligible) {
            int bp = banner == 1 ? 15 : 25;
            score += bp;
            factors.add("banner_emojis(+" + bp + ")");
        }
        if (bullets > 0 && formatSignalEligible) {
            int blp = bullets == 1 ? 10 : 25;
            score += blp;
            factors.add("bullet_points(+" + blp + ")");
        }
        if (lines.size() >= 4 && formatSignalEligible) { score += 15; factors.add("multiblock_layout(+15)"); }
        if (hasSaleVerb && ASSET_SPEC_RE.matcher(prose).find()) {
            score += 15;
            factors.add("asset_specifiers(+15)");
        }
        if (customEmojiCount >= 3 && (adIntent || (isPing && (commercialCore || !foreignHandles.isEmpty())))) {
            score += 20;
            factors.add("custom_emoji_wall_" + customEmojiCount + "(+20)");
        }
        if (hasUrlEntity && (adIntent || (isPing && (commercialCore || (hasDmCta && commercialCore) || customEmojiCount >= 2 || text.length() > 220)))) {
            score += 20;
            factors.add("embedded_url_entity(+20)");
        }
        if (text.length() > 220 && (adIntent || (isPing && (commercialCore || hasLinks || hasUrlEntity
                || !foreignHandles.isEmpty() || customEmojiCount >= 3 || priceCount > 0
                || catalogueRows >= 2 || bullets >= 2)))) {
            score += 40;
            factors.add("long_ad_wall(+40)");
        }

        boolean commercial = commercialCore || hasEmojiRouting || hasTextRouting;
        boolean combo = (topicPoints > 0 && (hasSaleVerb || hasSellerAsk || hasEmojiRouting || hasTextRouting
                || hasDmCta || hasLinks || priceCount > 0 || hasPromo || !foreignHandles.isEmpty()
                || hasNonFormatObfFlag || (strongTopic && multiHitTopic) || topics.size() >= 2
                || hasInlineUrlButtons || isForwardedFromChannel))
                || (hasInlineUrlButtons && (hasLinks || hasPromo || hasDmCta || isForwardedFromChannel));
        if (combo) {
            score += 20;
            factors.add("commercial_combo(+20)");
        } else if (hasSaleVerb && (hasDmCta || hasLinks || !foreignHandles.isEmpty())) {
            score += 15;
            factors.add("offer_with_contact(+15)");
        }

        if (isDeletedSender && isPing) {
            score += 15;
            factors.add("deleted_account_sender(+15)");
        }
        int damp = 0;
        if (combined.normalized.contains("?") && !hasEmojiRouting && !hasTextRouting) {
            damp += 25;
            factors.add("question_mark(-25)");
        }
        if (combined.normalized.length() < 70 && lines.size() <= 1) {
            damp += 25;
            factors.add("short_single_line(-25)");
        }
        boolean structuredLayout = lines.size() >= 3 && (hasTextRouting || hasEmojiRouting || bullets > 0 || contactSection || priceCount >= 2);
        if (CONVO_RE.matcher(prose).find() && !structuredLayout && !hasEmojiRouting && bullets == 0) {
            damp += 15;
            factors.add("conversational_markers(-15)");
        }
        int cap = (explicitAd || coldAdOutreach || bypassDampeners || hasSellerAsk || combo || hasNonFormatObfFlag || catalogueOffer) ? 0
                : (strongTopic ? 10 : (commercial && score >= 70 ? 20 : 40));
        score = Math.max(0, score - Math.min(damp, cap));

        boolean isLead = false;
        if (isLeadCheckAllowed
                && !PING_PHANTOM.equals(pingKind)
                && !PING_STEALTH.equals(pingKind)
                && !hiddenOrMassEntity
                && !sigMatched
                && !coldAdOutreach
                && !bypassDampeners
                && meta.isEmpty() && !catalogueOffer && !explicitAd && !hasInlineUrlButtons) {
            boolean strongCommercial = hasSellerAsk || hasTextRouting || hasEmojiRouting || hasLinks
                    || (!foreignHandles.isEmpty() && (topicPoints > 0 || hasSaleVerb || hasDmCta));
            if (!strongCommercial && isGenuineBuyerQuestion(text, ownUsernames)) {
                score = 0;
                isLead = true;
                factors.add("genuine_buyer_question(veto)");
            }
        }

        boolean autoRead = score >= SPAM_THRESHOLD;
        if (explicitAd || coldAdOutreach) {
            autoRead = true;
        } else if (!isLead && !isPing) {
            boolean strongContact = hasEmojiRouting || hasTextRouting || hasDmCta || contactSection
                    || !foreignHandles.isEmpty() || hasLinks || hasInlineUrlButtons;
            boolean saleOrCombo = hasSaleVerb || hasSellerAsk || combo || adPromoPhrase;
            autoRead = hasRepeatedDestinationAndJoin(combined.normalized, prose)
                    || (score >= 80 && (catalogueOffer || (strongContact && saleOrCombo)));
        } else if (!isLead && PING_NAME.equals(pingKind) && score >= SPAM_THRESHOLD - 15) {
            autoRead = true;
        } else if (!isLead && isPing && visualMedia) {
            String rest = NON_WORD_STRIP_RE.matcher(HANDLE_STRIP_RE.matcher(text).replaceAll(" ")).replaceAll("");
            autoRead = rest.length() < 12 || score >= SPAM_THRESHOLD - 15;
        } else if (!isLead && isPing && score >= SPAM_THRESHOLD - 15) {
            autoRead = true;
        }

        String trigger = factors.isEmpty() ? "low_score" : factors.get(0);
        return new SpamReport(score, score >= SPAM_THRESHOLD, autoRead, false, explicitAd, isLead,
                trigger, factors, combined.flags, combined.normalized);
    }

    /**
     * Records one non-contact message from {@code senderId} in the 10-minute burst window
     * and computes the burst-adjusted verdict from an already-computed {@link SpamReport}
     * without re-running {@link #diagnose}.
     */
    public static int recordSenderBurstVerdict(long senderId, SpamReport report, boolean isGroup) {
        if (senderId == 0L || report == null) return VERDICT_OK;
        long now = System.currentTimeMillis();
        if (senders.size() > 512) {
            senders.entrySet().removeIf(e -> now - e.getValue().windowStart > WINDOW_MS);
            if (senders.size() > 512) senders.clear();
        }
        final int[] computedScore = new int[1];
        senders.compute(senderId, (k, existing) -> {
            SenderState s;
            if (existing == null || now - existing.windowStart > WINDOW_MS) {
                s = new SenderState(now);
                s.messages = 1;
            } else {
                s = existing;
                s.messages++;
            }
            int eff = report.score + (s.messages >= 3 && report.score >= 25 ? 20 : 0);
            s.score = Math.max(s.score, eff);
            computedScore[0] = s.score;
            return s;
        });

        int finalScore = computedScore[0];
        if (isGroup && (report.isHardSpam || report.isExplicitAd || finalScore >= 85)) return VERDICT_DELETE;
        if (finalScore >= SPAM_THRESHOLD) return VERDICT_MUTE;
        return VERDICT_OK;
    }

    /** Score one inbound message and return VERDICT_OK / VERDICT_MUTE / VERDICT_DELETE. */
    public static int judge(long dialogId, long senderId, String text,
                            boolean isContact, boolean isGroup) {
        if (!ColgramConfig.isSpamGuardEnabled()) return VERDICT_OK;
        if (dialogId == 0 || senderId == 0 || isContact) return VERDICT_OK;
        if (ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialogId)
                || ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(senderId)) {
            return VERDICT_OK;
        }
        if (ColgramColemailerEngine.getInstance().isWhitelisted(senderId)) return VERDICT_OK;
        if (text == null) text = "";

        SpamReport report = diagnose(text, "", null, !isGroup, false, false, false, false, Collections.emptyList());
        return recordSenderBurstVerdict(senderId, report, isGroup);
    }

    public static void reset(long senderId) {
        senders.remove(senderId);
    }

    private static boolean hasRepeatedDestinationAndJoin(String clean, String prose) {
        if (!JOIN_PROMO_RE.matcher(prose).find()) return false;
        Matcher m = DEST_RE.matcher(clean);
        Set<String> seen = new HashSet<>();
        int total = 0;
        while (m.find()) {
            total++;
            seen.add(m.group(1));
        }
        return total >= 2 && seen.size() < total;
    }

    private static int countCountryFlags(String text) {
        int count = 0;
        for (String flag : COUNTRY_FLAGS) {
            if (text.contains(flag)) count++;
        }
        return count;
    }

    private static int countDistinctMatches(Pattern pat, String text) {
        Set<String> seen = new HashSet<>();
        Matcher m = pat.matcher(text);
        while (m.find()) seen.add(m.group(0));
        return seen.size();
    }

    private static int countMatches(Pattern pat, String text) {
        int c = 0;
        Matcher m = pat.matcher(text);
        while (m.find()) c++;
        return c;
    }

    public static void recordOutgoingInteraction(long userId) {
        if (userId <= 0L) return;
        long now = System.currentTimeMillis();
        if (recentUserInteractedSenders.size() >= MAX_INTERACTION_CACHE) {
            recentUserInteractedSenders.entrySet().removeIf(e -> (now - e.getValue()) > INTERACTION_TTL_MS);
            if (recentUserInteractedSenders.size() >= MAX_INTERACTION_CACHE) {
                recentUserInteractedSenders.clear();
            }
        }
        recentUserInteractedSenders.put(userId, now);
    }

    public static boolean hasRecentInteraction(long userId, long nowMs) {
        if (userId <= 0L) return false;
        Long ts = recentUserInteractedSenders.get(userId);
        if (ts == null) return false;
        if ((nowMs - ts) > INTERACTION_TTL_MS) {
            recentUserInteractedSenders.remove(userId, ts);
            return false;
        }
        return true;
    }

    /**
     * Layer (d): Big-group unsolicited stranger ping ("без моего база") protection.
     * In groups with >= 50 participants, blocks pings from non-contacts that are neither
     * whitelisted, recently interacted with in the last 24h, nor a genuine reply to self.
     */
    public static boolean isUnsolicitedStrangerBigGroupPing(long senderId,
                                                            int participantsCount,
                                                            boolean isContact,
                                                            boolean isWhitelisted,
                                                            boolean isGenuineReplyToSelf,
                                                            boolean antiPingStrangersEnabled,
                                                            long nowMs) {
        if (!antiPingStrangersEnabled) return false;
        if (participantsCount < 50) return false;
        if (isContact || isWhitelisted || isGenuineReplyToSelf) return false;
        if (senderId > 0L && hasRecentInteraction(senderId, nowMs)) return false;
        return true;
    }

    /**
     * Strict collapse gate for the optional "Скрывать текст спам-пингов" toggle:
     * NEVER hides non-ping group messages and NEVER hides ordinary clean stranger mentions (score < 65).
     * Collapses ONLY verified spam/ad/stealth/mass-mention pings actually directed at the user.
     */
    public static boolean shouldCollapseAsSpamPing(boolean isPing, String pingKind,
                                                   boolean hiddenOrMassEntity, SpamReport report) {
        if (!isPing || report == null || report.isLead) return false;
        if (report.isHardSpam || report.isExplicitAd) return true;
        if (PING_STEALTH.equals(pingKind) || hiddenOrMassEntity) return true;
        return report.isSpam && report.score >= 65;
    }

    public static void recordSenderSpamHit(long senderId, long dialogId) {
        if (senderId == 0L) return;
        long now = System.currentTimeMillis();
        if (senderId > 0L && hasRecentInteraction(senderId, now)) return;
        if (senderReputation.size() >= MAX_REPUTATION_ENTRIES) {
            senderReputation.entrySet().removeIf(e -> (now - e.getValue().lastSeenMs) > REPUTATION_TTL_MS);
            if (senderReputation.size() >= MAX_REPUTATION_ENTRIES) senderReputation.clear();
        }
        senderReputation.compute(senderId, (k, existing) -> {
            ReputationEntry entry = (existing == null || (now - existing.lastSeenMs) > REPUTATION_TTL_MS)
                    ? new ReputationEntry() : existing;
            entry.lastSeenMs = now;
            entry.hitCount++;
            if (dialogId != 0L && entry.groups.size() < 16) entry.groups.add(dialogId);
            return entry;
        });
    }

    public static void recordUserFeedbackNotSpam(long senderId) {
        if (senderId == 0L) return;
        senderReputation.remove(senderId);
        senders.remove(senderId);
        if (senderId > 0L) {
            recordOutgoingInteraction(senderId);
        }
    }

    public static int getSenderReputationBonus(long senderId) {
        if (senderId == 0L) return 0;
        ReputationEntry entry = senderReputation.get(senderId);
        if (entry == null) return 0;
        long now = System.currentTimeMillis();
        if ((now - entry.lastSeenMs) > REPUTATION_TTL_MS) {
            senderReputation.remove(senderId, entry);
            return 0;
        }
        synchronized (entry) {
            if (entry.hitCount >= 2 || entry.groups.size() >= 2) return 45;
            if (entry.hitCount == 1) return 25;
        }
        return 0;
    }

    public static long computeTemplateFingerprint(String normalized) {
        if (normalized == null || normalized.length() < MIN_TEMPLATE_NORM_LEN) return 0L;
        long h = 0xcbf29ce484222325L;
        int kept = 0;
        boolean lastSpace = true;
        for (int i = 0, n = normalized.length(); i < n; i++) {
            char c = normalized.charAt(i);
            if (Character.isWhitespace(c)) {
                if (lastSpace) continue;
                c = ' ';
                lastSpace = true;
            } else if (c >= '0' && c <= '9') {
                c = '#';
                lastSpace = false;
            } else {
                lastSpace = false;
            }
            h ^= c;
            h *= 0x100000001b3L;
            kept++;
        }
        return kept >= MIN_TEMPLATE_NORM_LEN ? h : 0L;
    }

    public static int recordAndScoreTemplate(long fingerprint, long senderId, long dialogId, boolean markKnownSpam) {
        if (fingerprint == 0L) return 0;
        long now = System.currentTimeMillis();
        if (templateFingerprints.size() >= MAX_TEMPLATE_ENTRIES) {
            templateFingerprints.entrySet().removeIf(e -> (now - e.getValue().lastSeenMs) > REPUTATION_TTL_MS);
            if (templateFingerprints.size() >= MAX_TEMPLATE_ENTRIES) templateFingerprints.clear();
        }
        final int[] bonus = new int[1];
        templateFingerprints.compute(fingerprint, (k, existing) -> {
            TemplateEntry entry = (existing == null || (now - existing.lastSeenMs) > REPUTATION_TTL_MS)
                    ? new TemplateEntry() : existing;
            synchronized (entry) {
                boolean hadOtherDialog = dialogId != 0L && !entry.dialogs.isEmpty() && !entry.dialogs.contains(dialogId);
                boolean hadOtherSender = senderId != 0L && !entry.senders.isEmpty() && !entry.senders.contains(senderId);
                if (entry.knownSpam) {
                    bonus[0] = Math.max(bonus[0], 45);
                }
                if (hadOtherSender && (hadOtherDialog || entry.knownSpam)) {
                    bonus[0] = Math.max(bonus[0], 35);
                } else if (hadOtherDialog) {
                    bonus[0] = Math.max(bonus[0], 30);
                }
                entry.lastSeenMs = now;
                if (markKnownSpam) entry.knownSpam = true;
                if (dialogId != 0L && entry.dialogs.size() < 16) entry.dialogs.add(dialogId);
                if (senderId != 0L && entry.senders.size() < 16) entry.senders.add(senderId);
            }
            return entry;
        });
        return bonus[0];
    }

    public static void resetReputationForTest() {
        senderReputation.clear();
    }

    public static void resetTemplatesForTest() {
        templateFingerprints.clear();
    }

    public static void resetInteractionsForTest() {
        recentUserInteractedSenders.clear();
    }

    private static final Set<String> ALLOWED_NAME_SUFFIXES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "а", "я", "у", "ю", "е", "ы", "и", "ь", "ой", "ей", "ом", "ем", "ёй", "ём", "s"
    )));

    private static boolean isAllowedNameSuffix(String suffix) {
        return suffix != null && !suffix.isEmpty() && ALLOWED_NAME_SUFFIXES.contains(suffix);
    }

    private static String lettersOnly(String raw) {
        if (raw == null) return "";
        return NON_ALNUM_CYR_RE.matcher(
                Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
        ).replaceAll("");
    }
}

package org.telegram.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Outline;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;

import org.colgram.core.ColgramBuildFlags;
import org.colgram.core.ColgramProxyManager;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ColgramGuideSheet — flagship animated interactive walkthrough sheet & 12-guide Hub for Colgram.
 *
 * Hosts REAL Professor Koliti (R.drawable.koliti_avatar) both inside the 60fps Canvas preview stage
 * and LIVE on the real screen via ColgramSpotlightOverlay, with instant search, 6 category filters,
 * 1-tap direct «На экране» launch on every card, and calm 6s reading pace with manual auto-pause.
 */
public final class ColgramGuideSheet {

    public static final String GUIDE_COLEMAILER = "colemailer";
    public static final String GUIDE_VPN = "vpn";
    public static final String GUIDE_FAKECHAT = "fakechat";
    public static final String GUIDE_PRIVACY = "privacy";
    public static final String GUIDE_LOCAL_PROFILE = "local_profile";
    public static final String GUIDE_PLUGINS = "plugins";
    public static final String GUIDE_NEWS = "news";
    public static final String GUIDE_CHATS_FILTERS = "chats_filters";
    public static final String GUIDE_BATTERY_BACKUP = "battery_backup";
    public static final String GUIDE_PREMIUM = "premium";
    public static final String GUIDE_UPDATES = "updates";
    public static final String GUIDE_DESIGN_BARS = "design_bars";

    public static final int CAT_ALL = 0;
    public static final int CAT_NETWORK = 1;
    public static final int CAT_CHATS = 2;
    public static final int CAT_PRIVACY = 3;
    public static final int CAT_TOOLS = 4;
    public static final int CAT_DESIGN = 5;

    private static final String[] HUB_CATEGORIES = new String[] {
            "Все",
            "Сеть и VPN",
            "Общение",
            "Приватность",
            "Инструменты",
            "Дизайн"
    };

    /** Legacy public constant kept for API compatibility; player uses calm AUTO_ADVANCE_READ_MS. */
    public static final long AUTO_ADVANCE_MS = 3500L;
    private static final long AUTO_ADVANCE_READ_MS = 6000L;
    private static final String PREFS_NAME = "colgram_guides_v1";
    private static final Handler UI_HANDLER = new Handler(Looper.getMainLooper());
    private static WeakReference<BottomSheet> activeSheetRef;

    private ColgramGuideSheet() {}

    public static final class StepSpec {
        public final int sceneId;
        public final String title;
        public final String body;
        public final String tip;
        public final String spotlightTag;
        public final int spotlightActionBarId;
        public final String spotlightTextHint;
        public final String spotlightCardHint;
        public final String kolitiSpeech;

        public StepSpec(
                int sceneId,
                String title,
                String body,
                String tip,
                String spotlightTag,
                int spotlightActionBarId,
                String spotlightTextHint,
                String spotlightCardHint
        ) {
            this(sceneId, title, body, tip, spotlightTag, spotlightActionBarId,
                    spotlightTextHint, spotlightCardHint, title);
        }

        public StepSpec(
                int sceneId,
                String title,
                String body,
                String tip,
                String spotlightTag,
                int spotlightActionBarId,
                String spotlightTextHint,
                String spotlightCardHint,
                String kolitiSpeech
        ) {
            this.sceneId = sceneId;
            this.title = title;
            this.body = body;
            this.tip = tip;
            this.spotlightTag = spotlightTag;
            this.spotlightActionBarId = spotlightActionBarId;
            this.spotlightTextHint = spotlightTextHint;
            this.spotlightCardHint = spotlightCardHint;
            this.kolitiSpeech = TextUtils.isEmpty(kolitiSpeech) ? title : kolitiSpeech;
        }
    }

    public static final class GuideSpec {
        public final String id;
        public final String title;
        public final String shortSummary;
        public final int iconRes;
        public final int accentColor;
        public final int category;
        public final String keywords;
        public final List<StepSpec> steps;

        GuideSpec(
                String id,
                String title,
                String shortSummary,
                int iconRes,
                int accentColor,
                int category,
                String keywords,
                List<StepSpec> steps
        ) {
            this.id = id;
            this.title = title;
            this.shortSummary = shortSummary;
            this.iconRes = iconRes;
            this.accentColor = accentColor;
            this.category = category;
            this.keywords = keywords == null ? "" : keywords.toLowerCase(Locale.ROOT);
            this.steps = Collections.unmodifiableList(steps);
        }
    }

    private static final List<GuideSpec> ALL_GUIDES = Collections.unmodifiableList(Arrays.asList(
            // 1. Обход блокировок и VPN (5 шагов)
            new GuideSpec(
                    GUIDE_VPN,
                    "Обход блокировок и VPN",
                    "Обход для Telegram, системный режим для браузера и YouTube, WARP и подписки",
                    R.drawable.outline_shield_check,
                    ColgramMenuChrome.COLOR_EMERALD,
                    CAT_NETWORK,
                    "впн vpn обход dpi варп warp vless hysteria прокси звонки youtube браузер сеть",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_ROUTING,
                                    "Звонки и статус соединения",
                                    "Выберите отдельный маршрут для голосовых и видеозвонков. Текущую задержку видно в верхней карточке.",
                                    "",
                                    "guide_vpn_calls", 0, "Звонки",
                                    "Маршрут звонков",
                                    "Отдельный маршрут удерживает стабильный звук в звонках."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_SUBS,
                                    "Встроенный Cloudflare WARP",
                                    "Включается одной кнопкой и помогает в сложных мобильных сетях. Пока активен WARP, обычный прокси ставится на паузу.",
                                    "",
                                    "guide_vpn_warp", 0, "WARP",
                                    "Подключение WARP",
                                    "На сложной мобильной сети включите WARP одним нажатием."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_SYSTEM,
                                    "Обход для всех приложений",
                                    "Поднимает системный туннель Android, чтобы без блокировок работали не только чаты, но и YouTube или браузер.",
                                    "",
                                    "guide_vpn_system", 0, "Обход для всех приложений",
                                    "Системный туннель",
                                    "Системный туннель открывает доступ для YouTube и браузера."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_LOCAL,
                                    "Локальный обход для Telegram",
                                    "Работает по умолчанию только внутри Telegram без сторонних VPN. При включённом внешнем VPN трафик пойдёт напрямую без конфликта.",
                                    "",
                                    "guide_vpn_local", 0, "Локальный слой",
                                    "Локальный обход",
                                    "Локальный обход работает сразу только для Telegram."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_SUBS,
                                    "Свои подписки VLESS и Hysteria",
                                    "Вставьте ссылку подписки или ключ, чтобы выбирать страну и переключать серверы в Colgram. Список обновляется одной кнопкой.",
                                    "",
                                    "guide_vpn_sub_import", 0, "Импорт VPN-подписки",
                                    "Импорт подписки",
                                    "Вставьте ссылку подписки и выбирайте нужный сервер."
                            )
                    )
            ),

            // 2. Рассылка Colemailer (5 шагов)
            new GuideSpec(
                    GUIDE_COLEMAILER,
                    "Рассылка Colemailer",
                    "Выбор папок, шаблон с подстановкой имени, команды в Избранном и пауза",
                    R.drawable.msg_send,
                    ColgramMenuChrome.COLOR_CYAN,
                    CAT_TOOLS,
                    "рассылка colemailer колемайлер пауза шаблон папки автоотправка команды избранное",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_FOLDERS,
                                    "Выбор папок и чатов",
                                    "Отметьте папки или откройте «Включить / исключить чаты». Боты, архив и каналы без прав на запись отсеиваются автоматически.",
                                    "",
                                    "guide_colemailer_include", 0, "Включить / исключить чаты",
                                    "Выбор получателей",
                                    "Отметьте папки — боты и архив отфильтруются сами."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_TEMPLATE,
                                    "Текст шаблона и пауза",
                                    "Поддерживаются подстановки {first_name}, {name} и {time}, вложения и случайная пауза между сообщениями. Перед стартом доступен пробный прогон.",
                                    "",
                                    "guide_colemailer_template", 0, "Текст шаблона",
                                    "Шаблон и пауза",
                                    "Задайте текст с {first_name} и интервал между отправками."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_BANG,
                                    "Команды в Избранном",
                                    "Напишите !инструкция себе в Избранное, чтобы менять текст, папки и управлять запуском из чата. Команды работают только для вас.",
                                    "",
                                    "guide_colemailer_commands", 0, "Управление командами",
                                    "Команды в Избранном",
                                    "Команда !инструкция в Избранном управляет рассылкой."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_RUN,
                                    "Запуск рассылки",
                                    "Когда получатели и текст настроены, нажмите кнопку запуска в правом верхнем углу. Прогресс отправки отображается сразу.",
                                    "",
                                    "guide_colemailer_start", 1, "Запустить рассылку",
                                    "Кнопка запуска",
                                    "Кнопка в правом верхнем углу запускает отправку."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_RUN,
                                    "Пауза без удаления",
                                    "Чтобы остановить рассылку без удаления — нажмите «Пауза» в меню ⋮ чата или выключите тумблер в ColeMailer: рассылка сохранится, её можно снова включить, изменить или удалить.",
                                    "",
                                    "guide_colemailer_start_row", 0, "Запустить рассылку",
                                    "Пауза и сохранение",
                                    "Кнопка «Пауза» останавливает отправку с сохранением настроек."
                            )
                    )
            ),

            // 3. Фейк-чат (Песочница) — 4 шага
            new GuideSpec(
                    GUIDE_FAKECHAT,
                    "Фейк-чат (Песочница)",
                    "Локальные диалоги в стиле Telegram: смена стороны, правка сообщений и реакции",
                    R.drawable.msg_secret,
                    ColgramMenuChrome.COLOR_CRIMSON,
                    CAT_CHATS,
                    "фейк чат fakechat локальный перенос отправитель премиум эмодзи реакции",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_CREATE,
                                    "Создание или перенос чата",
                                    "Нажмите «+», чтобы создать локальный диалог с любым именем и аватаром или перенести переписку из обычного чата. Данные хранятся только на устройстве.",
                                    "",
                                    "guide_fakechat_create", 0, "Создать",
                                    "Новый диалог",
                                    "Новый диалог создаётся локально и не уходит в сеть."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_SWIPE,
                                    "Правка, свайп-ответ и эмодзи",
                                    "Нажмите на сообщение, чтобы изменить текст, время или реакцию, зажмите для выделения или свайпните влево для ответа. Доступны все Premium-эмодзи.",
                                    "",
                                    "guide_fakechat_list", 0, "Фейк-чат",
                                    "Правка и ответы",
                                    "Нажмите на сообщение для правки или свайпните для ответа."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_HOLD_SEND,
                                    "Переключение отправителя",
                                    "Удерживайте кнопку Отправить, чтобы выбрать сторону: от себя или от собеседника. Долгое нажатие на скрепку добавляет медиа от нужного лица.",
                                    "",
                                    "guide_fakechat_send", 0, "Отправить",
                                    "Выбор стороны",
                                    "Удерживайте кнопку Отправить для смены стороны."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_STEALTH,
                                    "Чистый экран чата",
                                    "Внутри диалога нет лишних плашек и меток. Настройки даты, статуса и форматирования открываются в меню ⋮ или через долгое нажатие на скрепку.",
                                    "",
                                    "guide_fakechat_stealth", 0, "Доп. инструменты",
                                    "Скрытые настройки",
                                    "Дополнительные параметры открываются через меню ⋮."
                            )
                    )
            ),

            // 4. Премиум Colgram (бесплатно) — 5 шагов
            new GuideSpec(
                    GUIDE_PREMIUM,
                    "Премиум Colgram (бесплатно)",
                    "Локальные Premium-стикеры, перевод чатов, расшифровка голосовых, теги и ускорение",
                    R.drawable.msg_premium_liststar,
                    ColgramMenuChrome.COLOR_VIOLET,
                    CAT_TOOLS,
                    "премиум premium стикеры перевод голосовые гс теги избранное ускорение загрузка реклама",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PREMIUM_OVERVIEW,
                                    "Доступные функции",
                                    "Здесь собраны функции уровня Premium, которые работают локально на обычном аккаунте. Включайте только то, чем пользуетесь.",
                                    "",
                                    "guide_premium_hub", 0, "Colgram Premium",
                                    "Обзор функций",
                                    "Локальные функции включаются в этом разделе по одной."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PREMIUM_EMOJIS,
                                    "Premium-стикеры без подписки",
                                    "Включите переключатель, чтобы отправлять Premium-стикеры в любых чатах без ограничений.",
                                    "",
                                    "guide_premium_stickers", 0, "Бесплатные Premium-стикеры",
                                    "Стикеры",
                                    "После включения стикеры отправляются без замков."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PREMIUM_ADBLOCK_SPEED,
                                    "Ускорение загрузок и скрытие рекламы",
                                    "Ускоряет загрузку тяжёлых видео и документов в несколько потоков и убирает рекламные посты и баннеры подписки.",
                                    "",
                                    "guide_premium_speed", 0, "Ускорение скачивания",
                                    "Скорость и промо",
                                    "Многопоточная загрузка ускоряет видео и скрывает промо."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PREMIUM_OVERVIEW,
                                    "Теги в Избранном",
                                    "Помечайте заметки, ссылки и файлы цветными эмодзи-тегами со своими названиями. Набор тегов можно сохранить и перенести.",
                                    "",
                                    "guide_premium_tags", 0, "теги в Избранном",
                                    "Теги заметок",
                                    "Теги помогают быстро находить заметки в Избранном."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PREMIUM_TRANSLATE,
                                    "Перевод чата и расшифровка голосовых",
                                    "Добавляет кнопку «Перевести чат» в шапке диалогов и каналов, а также расшифровку голосовых и видеосообщений в текст.",
                                    "",
                                    "guide_premium_translate", 0, "перевод",
                                    "Перевод и текст",
                                    "Перевод чата и расшифровка голосовых включаются здесь."
                            )
                    )
            ),

            // 5. Новости как в Telegram Premium — 4 шага
            new GuideSpec(
                    GUIDE_NEWS,
                    "Новости как в Telegram Premium",
                    "Вкладки «Для Вас» и «Добавлены», компактный вид, перевод постов и фильтры каналов",
                    R.drawable.msg_channel,
                    ColgramMenuChrome.COLOR_BLUE,
                    CAT_CHATS,
                    "новости лента каналы для вас добавлены компактный перевод фильтр поиск",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_NEWS_TABS,
                                    "Вкладки «Для Вас» и «Добавлены»",
                                    "«Для Вас» собирает свежие посты из всех подписок, а «Добавлены» — только из каналов, которые вы отобрали вручную.",
                                    "",
                                    "guide_news_tabs", 0, "Добавлены",
                                    "Переключение вкладок",
                                    "Переключайте общую ленту и личную подборку вверху."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_NEWS_COMPACT,
                                    "Компактный режим и полные посты",
                                    "Кнопка в правом верхнем углу переключает компактный список заголовков и полные карточки с медиа. Нажатие на пост открывает оригинал в канале.",
                                    "",
                                    "guide_news_compact", 0, "Компактный",
                                    "Вид ленты",
                                    "Кнопка вверху меняет компактный список и полные посты."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_NEWS_TRANSLATE,
                                    "Перевод иностранных каналов",
                                    "Нажмите «Переводить» на баннере или включите автоперевод в настройках ленты. Оригинал можно вернуть одним нажатием.",
                                    "",
                                    "guide_news_translate", 0, "Переводить",
                                    "Автоперевод",
                                    "Зарубежные публикации переводятся прямо в ленте."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_NEWS_FILTER,
                                    "Фильтр каналов и поиск",
                                    "Иконка настроек слева вверху позволяет добавить каналы в «Добавлены» или скрыть лишние, а строка поиска ищет по всем постам.",
                                    "",
                                    "guide_news_filter", 0, "Настройка ленты",
                                    "Фильтрация каналов",
                                    "Слайдеры слева отбирают нужные каналы для ленты."
                            )
                    )
            ),

            // 6. Невидимка и Анти-удаление — 5 шагов (CATEGORY_PRIVACY)
            new GuideSpec(
                    GUIDE_PRIVACY,
                    "Невидимка и Анти-удаление",
                    "Максимальная анонимность, режим призрака, сохранение удалённых сообщений и правки",
                    R.drawable.msg_viewchats,
                    ColgramMenuChrome.COLOR_INDIGO,
                    CAT_PRIVACY,
                    "невидимка призрак ghost антиудаление удалённые удаленные история правок анонимность маскировка",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_GHOST,
                                    "Максимальная анонимность",
                                    "Один переключатель сразу активирует режим призрака, скрытый просмотр историй и базовую защиту приватности. Детали можно поправить ниже.",
                                    "",
                                    "guide_privacy_maxanon", 0, "Максимальная анонимность",
                                    "Общий режим",
                                    "Общий переключатель включает базовую анонимность сразу."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_GHOST,
                                    "Режим призрака (Невидимка)",
                                    "Скрывает чтение сообщений, статус «печатает…» и выход в сеть. Быстрый тумблер также есть в панели QuickBar над чатами.",
                                    "",
                                    "guide_privacy_ghost", 0, "призрака",
                                    "Скрытие активности",
                                    "Невидимка скрывает статус онлайна и прочтения."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_ANTIDELETE,
                                    "Анти-удаление сообщений",
                                    "Сохраняет удалённые сообщения и посты локально на устройстве с пометкой «удалено». Старые записи можно очистить через меню ⋮.",
                                    "",
                                    "guide_privacy_antidelete", 0, "Анти-удаление",
                                    "Сохранение удалённых",
                                    "Удалённые сообщения остаются на телефоне с меткой."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_EDIT_HISTORY,
                                    "История правок",
                                    "Нажмите на изменённое сообщение и откройте «История изменений», чтобы посмотреть прошлые версии текста и медиа.",
                                    "",
                                    "guide_privacy_history", 0, "История",
                                    "Версии правок",
                                    "Прежние версии текста и фото хранятся локально."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_MENTIONS,
                                    "Маскировка устройства",
                                    "Скрывает реальную модель телефона в списке активных сессий. Модель для подмены можно выбрать строкой ниже.",
                                    "",
                                    "guide_privacy_cloak", 0, "Маскировка",
                                    "Подмена модели",
                                    "Подмена скрывает точную модель устройства в сессиях."
                            )
                    )
            ),

            // 7. Антипинг, антиреакции и реклама — 4 шага (CATEGORY_CHATS)
            new GuideSpec(
                    GUIDE_CHATS_FILTERS,
                    "Антипинг, антиреакции и реклама",
                    "Скрытие рекламы, защита от спам-упоминаний, фильтр реакций и панель QuickBar",
                    R.drawable.msg_policy,
                    ColgramMenuChrome.COLOR_ROSE,
                    CAT_CHATS,
                    "антипинг антиреакции реклама спонсорские quickbar быстрая панель упоминания спам чаты",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_CHATS_ADBLOCK,
                                    "Блокировщик рекламы",
                                    "Убирает спонсорские посты в каналах, промо-строки в поиске и встроенную видеорекламу.",
                                    "",
                                    "guide_chats_adblock", 0, "Блокировать рекламу",
                                    "Скрытие рекламы",
                                    "Спонсорские посты и промо в каналах скрываются."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_CHATS_ANTIPING,
                                    "Анти-пинг в больших чатах",
                                    "Отключает назойливые @упоминания от незнакомцев в группах от 100 участников. Упоминания от ваших контактов приходят как обычно.",
                                    "",
                                    "guide_chats_antiping", 0, "Анти-пинг",
                                    "Защита от упоминаний",
                                    "Спам-упоминания от чужаков в больших группах заглушены."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_CHATS_ANTIREACTIONS,
                                    "Анти-реакции",
                                    "Скрывает реакции под постами везде, для выбранной папки (долгий тап по вкладке) или в конкретном чате через меню ⋮.",
                                    "",
                                    "guide_privacy_reactions", 0, "Анти-реакции",
                                    "Фильтр реакций",
                                    "Реакции можно скрыть везде, в папке или одном чате."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_GHOST,
                                    "Быстрая панель QuickBar",
                                    "Компактная полоска над списком чатов для быстрого включения Невидимки, обхода, Избранного и темы. Набор кнопок настраивается.",
                                    "",
                                    "guide_chats_quickbar", 0, "QuickBar",
                                    "Панель QuickBar",
                                    "Панель QuickBar выносит частые тумблеры над чатами."
                            )
                    )
            ),

            // 8. Локальный профиль и подарки — 4 шага
            new GuideSpec(
                    GUIDE_LOCAL_PROFILE,
                    "Локальный профиль и подарки",
                    "Локальные NFT-подарки вокруг аватара, значки Premium, галочка и цвета шапки",
                    R.drawable.menu_stars_gift,
                    ColgramMenuChrome.COLOR_AMBER,
                    CAT_DESIGN,
                    "профиль подарки nft нфт звезда премиум галочка статус шапка цвет оформление",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_TOGGLE,
                                    "Включение локального оформления",
                                    "Главный переключатель включает выбранные подарки, значки и цвета шапки. Оформление видно только на вашем телефоне.",
                                    "",
                                    "guide_profile_master", 0, "Включить локальное оформление",
                                    "Главный переключатель",
                                    "Оформление работает локально без запросов на сервер."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_GIFTS,
                                    "Подарки и NFT вокруг аватара",
                                    "Добавьте до 12 подарков из каталога Telegram, соберите свой NFT в конструкторе или используйте любой стикер.",
                                    "",
                                    "guide_profile_catalog", 0, "Каталог подарков Telegram",
                                    "Каталог подарков",
                                    "Выбранные подарки размещаются вокруг фото профиля."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_BADGES,
                                    "Значки и эмодзи-статус",
                                    "Добавьте локальную звезду Premium, галочку верификации и любой эмодзи-статус рядом с именем.",
                                    "",
                                    "guide_profile_badges", 0, "Локальная звезда",
                                    "Значки и статус",
                                    "Звезда, галочка и статус настраиваются для вашего профиля."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_THEME,
                                    "Цвет шапки профиля",
                                    "Выберите одну из 24 палитр или свой цвет градиента, а затем нажмите «Открыть мой профиль». Стиль можно экспортировать в файл.",
                                    "",
                                    "guide_profile_color", 0, "Цвет фона шапки",
                                    "Цвет шапки",
                                    "Выберите цвет фона шапки и проверьте вид в профиле."
                            )
                    )
            ),

            // 9. Версии и обновления Colgram — 4 шага
            new GuideSpec(
                    GUIDE_UPDATES,
                    "Версии и обновления Colgram",
                    "Выбор редакции (Основная или Koliti AI), многопоточная загрузка APK и проверка SHA-256",
                    R.drawable.msg_download,
                    ColgramMenuChrome.COLOR_EMERALD,
                    CAT_TOOLS,
                    "версии обновления apk апк скачать sha256 редакция основная koliti автообновление",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_UPDATES_FLAVORS,
                                    "Редакция Основная или Koliti AI",
                                    "Первая строка показывает вашу редакцию: лёгкую «Основную» или «Koliti AI» со встроенным ассистентом. Обновлятор сам подбирает нужный APK.",
                                    "",
                                    "guide_updates_flavor", 0, "Colgram Client",
                                    "Текущая редакция",
                                    "Нужный APK подбирается под вашу редакцию автоматически."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_UPDATES_AUTO,
                                    "Автопроверка обновлений",
                                    "Включите автопроверку для уведомлений о новых сборках. Кнопка ↻ вверху сразу обновляет список релизов.",
                                    "",
                                    "guide_updates_auto", 0, "Автопроверка обновлений",
                                    "Автопроверка",
                                    "Автопроверка сообщит о выходе новой версии."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_UPDATES_PARALLEL,
                                    "Загрузка в 4 потока",
                                    "«Проверить обновления сейчас» скачивает APK в 4 потока и поддерживает докачку при обрыве связи. Окно загрузки можно свернуть.",
                                    "",
                                    "guide_updates_download", 0, "Проверить обновления сейчас",
                                    "Проверка и загрузка",
                                    "Загрузка идёт в 4 потока с докачкой после обрыва."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_UPDATES_VERSIONS,
                                    "Выбор сборки из списка",
                                    "Нажмите на нужную сборку — приложение скачает файл, сверит контрольную сумму SHA-256 и запустит установку поверх текущей версии.",
                                    "",
                                    "guide_updates_list", 0, "Сборки Colgram",
                                    "Список сборок",
                                    "Перед установкой проверяется подпись SHA-256."
                            )
                    )
            ),

            // 10. Хранилище, файлы, батарея и бэкап — 4 шага (CATEGORY_TOOLS)
            new GuideSpec(
                    GUIDE_BATTERY_BACKUP,
                    "Хранилище, файлы, батарея и бэкап",
                    "Менеджер скачанных файлов, лимит кэша, режим фона и резервная копия настроек",
                    R.drawable.msg_download,
                    ColgramMenuChrome.COLOR_EMERALD,
                    CAT_TOOLS,
                    "батарея кэш память хранилище бесконечное файлы облако бэкап резервная копия перенос фон",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_TRAFFIC_SAVER,
                                    "Файлы Colgram",
                                    "В одном списке собраны скачанные фото, видео, документы и голосовые с сортировкой по размеру для быстрой очистки.",
                                    "",
                                    "guide_files_hub", 0, "Файлы",
                                    "Управление файлами",
                                    "Крупные видео и файлы легко найти и удалить списком."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_INFINITE_STORAGE,
                                    "Бесконечное хранилище и лимит кэша",
                                    "Задайте лимит локального кэша (например, 256 или 512 МБ). Лишние копии удаляются с телефона, но остаются в облаке Telegram.",
                                    "",
                                    "guide_infinite_storage", 0, "Бесконечное хранилище",
                                    "Лимит кэша",
                                    "Ограничьте локальный кэш — файлы останутся в облаке."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_BATTERY_OPTIMIZE,
                                    "Фоновая работа и батарея",
                                    "Настройте фоновый режим для стабильных уведомлений и снижения расхода заряда при выключенном экране.",
                                    "",
                                    "guide_battery_bg", 0, "фоновой",
                                    "Фоновый режим",
                                    "Настройка удерживает баланс между уведомлениями и зарядом."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_SETTINGS_BACKUP,
                                    "Резервная копия настроек",
                                    "Сохраните настройки, оформление, фильтры и зашифрованный сейф аккаунтов в один файл для переноса на другое устройство.",
                                    "",
                                    "guide_settings_backup", 0, "Резервная копия",
                                    "Бэкап настроек",
                                    "Настройки и сейф сохраняются в один файл под паролем."
                            )
                    )
            ),

            // 11. Плагины Colgram — 4 шага
            new GuideSpec(
                    GUIDE_PLUGINS,
                    "Плагины Colgram",
                    "Встроенные инструменты, каталог расширений и установка своих .py / .plugin файлов",
                    R.drawable.msg_customize,
                    ColgramMenuChrome.COLOR_VIOLET,
                    CAT_TOOLS,
                    "плагины plugins расширения python py автоответчик каталог скрипты модули",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_BUILTIN,
                                    "Встроенные модули",
                                    "Рассыльщик, Автоответчик, Ключевые слова, Журнал и экспорт встроены в клиент. Нажмите на пункт, чтобы задать правила.",
                                    "",
                                    "guide_plugins_builtin", 0, "Автоответчик",
                                    "Встроенные инструменты",
                                    "Встроенные модули включаются без сторонних файлов."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_CATALOG,
                                    "Каталог расширений",
                                    "Пролистайте до «Каталога расширений» и выберите модуль — он скачается и включится автоматически.",
                                    "",
                                    "guide_plugins_catalog", 0, "Каталог расширений",
                                    "Каталог модулей",
                                    "Модули из каталога скачиваются и включаются по нажатию."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_INSTALL,
                                    "Свой .py файл или ссылка",
                                    "Нажмите «+» в правом верхнем углу, чтобы написать скрипт, вставить ссылку или выбрать .py / .plugin файл на телефоне.",
                                    "",
                                    "guide_plugins_add", 104, "Установить по ссылке",
                                    "Добавление плагина",
                                    "Через «+» можно добавить плагин файлом или ссылкой."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_MANAGE,
                                    "Обновление и настройка плагина",
                                    "Кнопка обновления вверху подгружает свежий каталог, а долгое нажатие на модуль открывает настройки, код или удаление.",
                                    "",
                                    "guide_plugins_refresh", 103, "Новый плагин",
                                    "Управление плагинами",
                                    "Долгое нажатие открывает настройки и код плагина."
                            )
                    )
            ),

            // 12. Дизайн, цвета и нижняя панель — 4 шага (CATEGORY_APPEARANCE)
            new GuideSpec(
                    GUIDE_DESIGN_BARS,
                    "Дизайн, цвета и нижняя панель",
                    "Студия дизайна, цвет кружка выделения, вкладки нижней панели и Чистый режим",
                    R.drawable.msg_palette,
                    ColgramMenuChrome.COLOR_VIOLET,
                    CAT_DESIGN,
                    "дизайн тема цвета студия нижняя панель вкладки кружок выделения эффекты чистый режим интерфейс",
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_DESIGN_STUDIO,
                                    "Студия дизайна",
                                    "Настройте акцентный цвет, скругление сообщений и прозрачность карточек с мгновенным предпросмотром и автопроверкой контраста.",
                                    "",
                                    "guide_design_studio", 0, "Студия дизайна",
                                    "Студия дизайна",
                                    "Изменения цвета и скруглений сразу видны на превью."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_DESIGN_SELECTION,
                                    "Цвет кружка выделения",
                                    "Укажите цвет кружка с галочкой при выборе сообщений — в тон акцента вашей темы или собственный оттенок.",
                                    "",
                                    "guide_chats_selection_circle", 0, "Цвет кружка выделения",
                                    "Кружок выделения",
                                    "Кружок выделения можно привязать к акценту темы."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_DESIGN_BOTTOMBAR,
                                    "Нижняя панель вкладок",
                                    "Выберите, какие разделы показывать на нижней панели: Чаты, Новости, Контакты, Звонки или Настройки.",
                                    "",
                                    "guide_design_bottombar", 0, "Нижняя панель",
                                    "Нижняя панель",
                                    "Оставьте на нижней панели только нужные разделы."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_DESIGN_CLEAN_MODE,
                                    "Эффекты меню и Чистый режим",
                                    "Переключитесь на облегчённый «Чистый режим» без лишнего размытия, чтобы снизить нагрев и получить более плавный скролл.",
                                    "",
                                    "guide_battery_mode", 0, "Эффекты меню",
                                    "Эффекты меню",
                                    "Чистый режим убирает тяжёлый блюр для плавной работы."
                            )
                    )
            )
    ));

    // -------------------------------------------------------------------------
    // Public Static API (1-line calls from Settings / FakeChat / ProxyList / etc.)
    // -------------------------------------------------------------------------

    public static List<GuideSpec> getAllGuides() {
        return ALL_GUIDES;
    }

    public static GuideSpec findGuide(String guideId) {
        if (TextUtils.isEmpty(guideId)) return ALL_GUIDES.get(0);
        String key = guideId.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < ALL_GUIDES.size(); i++) {
            GuideSpec g = ALL_GUIDES.get(i);
            if (g.id.equals(key)) return g;
        }
        return ALL_GUIDES.get(0);
    }

    public static List<ColgramSpotlightOverlay.Step> buildSpotlightSteps(String guideId) {
        return buildSpotlightSteps(guideId, null);
    }

    public static List<ColgramSpotlightOverlay.Step> buildSpotlightSteps(String guideId, BaseFragment fragment) {
        GuideSpec spec = findGuide(guideId);
        String cls = fragment != null ? fragment.getClass().getSimpleName() : "";
        boolean onFakeChatList = "ColgramFakeChatListActivity".equals(cls);
        boolean onFakeChatScreen = "ColgramFakeChatActivity".equals(cls);
        List<ColgramSpotlightOverlay.Step> out = new ArrayList<>(spec.steps.size());
        for (int i = 0; i < spec.steps.size(); i++) {
            StepSpec s = spec.steps.get(i);
            String tag = s.spotlightTag;
            String textHint = s.spotlightTextHint;
            String cardHint = s.spotlightCardHint;
            String speech = s.kolitiSpeech;
            if (GUIDE_FAKECHAT.equals(spec.id)) {
                if (onFakeChatList && "guide_fakechat_send".equals(tag)) {
                    tag = "guide_fakechat_list";
                    textHint = "Фейк-чат";
                    cardHint = "Откройте чат и зажмите «Отправить»";
                    speech = "Откройте чат и удерживайте «Отправить» для смены стороны.";
                } else if (onFakeChatScreen && "guide_fakechat_create".equals(tag)) {
                    tag = "guide_fakechat_list";
                    textHint = "Фейк-чат";
                    cardHint = "Новые диалоги создаются на экране списка";
                    speech = "Новые диалоги создаются кнопкой «+» на экране списка.";
                }
            }
            out.add(new ColgramSpotlightOverlay.Step(
                    tag,
                    s.spotlightActionBarId,
                    -1,
                    textHint,
                    s.title,
                    s.body,
                    cardHint,
                    true,
                    speech,
                    s.tip,
                    spec.accentColor
            ));
        }
        return out;
    }

    public static boolean hasSeenGuide(Context context, String guideId) {
        if (context == null || TextUtils.isEmpty(guideId)) return false;
        try {
            SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            return org.colgram.core.ColgramConfig.safeGetBoolean(sp, "seen_" + guideId.trim(), false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void markGuideSeen(Context context, String guideId) {
        if (context == null || TextUtils.isEmpty(guideId)) return;
        try {
            SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            sp.edit().putBoolean("seen_" + guideId.trim(), true).apply();
        } catch (Throwable ignored) {}
    }

    public static void resetSeenGuides(Context context) {
        if (context == null) return;
        try {
            SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            sp.edit().clear().apply();
        } catch (Throwable ignored) {}
    }

    public static BottomSheet show(Context context, String guideId) {
        BaseFragment current = null;
        try {
            current = LaunchActivity.getSafeLastFragment();
        } catch (Throwable ignored) {}
        return showGuide(context, current, guideId, 0);
    }

    public static BottomSheet show(BaseFragment fragment, String guideId) {
        return showGuide(fragment, guideId);
    }

    public static BottomSheet showGuide(BaseFragment fragment, String guideId) {
        Context ctx = fragment != null ? fragment.getParentActivity() : null;
        return showGuide(ctx, fragment, guideId, 0);
    }

    public static BottomSheet showGuide(Context context, BaseFragment fragment, String guideId) {
        return showGuide(context, fragment, guideId, 0);
    }

    public static BottomSheet showGuide(Context context, BaseFragment fragment, String guideId, int initialStep) {
        Activity act = resolveActivity(context, fragment);
        if (act == null) return null;
        Theme.ResourcesProvider rp = fragment != null ? fragment.getResourceProvider() : null;
        GuideSpec guide = findGuide(guideId);
        return openGuidePlayerSheet(act, fragment, rp, guide, initialStep);
    }

    public static BottomSheet showAllGuidesHub(BaseFragment fragment) {
        Context ctx = fragment != null ? fragment.getParentActivity() : null;
        return showAllGuidesHub(ctx, fragment);
    }

    public static BottomSheet showAllGuidesHub(Context context, BaseFragment fragment) {
        Activity act = resolveActivity(context, fragment);
        if (act == null) return null;
        Theme.ResourcesProvider rp = fragment != null ? fragment.getResourceProvider() : null;
        return openGuidesHubSheet(act, fragment, rp);
    }

    // -------------------------------------------------------------------------
    // Flagship Interactive Guide Player Sheet (Calm 6s Reading + Auto-Pause)
    // -------------------------------------------------------------------------

    private static BottomSheet openGuidePlayerSheet(
            final Activity act,
            final BaseFragment fragment,
            final Theme.ResourcesProvider rp,
            final GuideSpec guide,
            int initialStep
    ) {
        if (!isValidActivity(act)) return null;
        dismissActiveSheet();
        ColgramGuideStageView.ensureRealKolitiBitmap(act);
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        final int readableAccent = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                guide.accentColor,
                pal.cardSurface,
                ColgramMenuChrome.resolveThemeAccentFallback(true),
                ColgramMenuChrome.resolveThemeAccentFallback(false),
                4.5);
        final int totalSteps = guide.steps.size();
        final int[] curIndex = {Math.max(0, Math.min(totalSteps - 1, initialStep))};
        final boolean[] autoPlaying = {true};
        final boolean[] allowHandleDismiss = {false};
        final AtomicBoolean cleaned = new AtomicBoolean(false);
        final AtomicBoolean modalSuppressed = new AtomicBoolean(false);

        final BottomSheet sheet = new BottomSheet(act, false, rp) {
            @Override
            protected boolean canDismissWithSwipe() {
                return allowHandleDismiss[0];
            }
        };
        sheet.openInterpolator = CubicBezierInterpolator.EASE_OUT_QUINT;
        sheet.openDuration = 280;

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(18));
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        // Drag handle zone
        FrameLayout handleZone = new FrameLayout(act);
        handleZone.setPadding(0, dp(4), 0, dp(8));
        handleZone.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) allowHandleDismiss[0] = true;
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) allowHandleDismiss[0] = false;
            return false;
        });
        handleZone.addView(ColgramUiKit.makeDragHandle(act, pal),
                LayoutHelper.createFrame(ColgramUiKit.HANDLE_WIDTH_DP, ColgramUiKit.HANDLE_HEIGHT_DP, Gravity.CENTER));
        root.addView(handleZone, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Header row: icon badge + title + step pill ("Шаг 1/N") + close button
        LinearLayout headerRow = new LinearLayout(act);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        FrameLayout badge = ColgramUiKit.makeIconBadge(
                act, guide.iconRes, guide.accentColor,
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x26 : 0x16),
                0
        );
        headerRow.addView(badge, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        LinearLayout titleCol = new LinearLayout(act);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        headerRow.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView headerTitle = new TextView(act);
        headerTitle.setText(guide.title);
        headerTitle.setTextColor(pal.textPrimary);
        headerTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f);
        headerTitle.setTypeface(AndroidUtilities.bold());
        headerTitle.setMaxLines(1);
        headerTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(headerTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final TextView stepBadgePill = ColgramUiKit.makePillChip(
                act,
                "Шаг 1/" + totalSteps,
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x28 : 0x16),
                readableAccent,
                0
        );
        headerRow.addView(stepBadgePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL, 6, 0, 8, 0));

        ImageView closeBtn = ColgramMenuChrome.makeSheetCloseButton(act, pal, sheet::dismiss);
        headerRow.addView(closeBtn, LayoutHelper.createLinear(32, 32));

        // Scrollable middle body (stage + controls + infoCard) so compact/scaled screens never clip CTAs
        ScrollView playerScroll = new ScrollView(act);
        playerScroll.setVerticalScrollBarEnabled(false);
        playerScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        LinearLayout playerBody = new LinearLayout(act);
        playerBody.setOrientation(LinearLayout.VERTICAL);
        playerScroll.addView(playerBody, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
        root.addView(playerScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f, 0, 0, 0, 10));

        // Animated 60fps Canvas Stage container (224dp, clean single card border)
        FrameLayout stageWrap = new FrameLayout(act);
        final ColgramGuideStageView stageView = new ColgramGuideStageView(act, rp);
        stageWrap.addView(stageView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 224));
        playerBody.addView(stageWrap, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Step indicator pills + Prev / Play-Pause / Next control row
        LinearLayout controlsRow = new LinearLayout(act);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER_VERTICAL);
        playerBody.addView(controlsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        final TextView prevBtn = makeCompactControlBtn(act, pal, "Назад", pal.chipSurface, pal.textPrimary, 0);
        controlsRow.addView(prevBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 4, 0));

        final LinearLayout pillsRow = new LinearLayout(act);
        pillsRow.setOrientation(LinearLayout.HORIZONTAL);
        pillsRow.setGravity(Gravity.CENTER);
        controlsRow.addView(pillsRow, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        final TextView[] stepPills = new TextView[totalSteps];
        for (int i = 0; i < totalSteps; i++) {
            TextView pill = new TextView(act);
            pill.setText(String.valueOf(i + 1));
            pill.setGravity(Gravity.CENTER);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
            pill.setTypeface(AndroidUtilities.bold());
            pill.setPadding(dp(7), dp(4), dp(7), dp(4));
            stepPills[i] = pill;
            pillsRow.addView(pill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    i == 0 ? 0 : 3, 0, 0, 0));
        }

        final ImageView playPauseBtn = new ImageView(act);
        playPauseBtn.setImageResource(R.drawable.msg_round_pause_m);
        playPauseBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        playPauseBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        playPauseBtn.setColorFilter(readableAccent, android.graphics.PorterDuff.Mode.SRC_IN);
        ColgramMenuChrome.attachTactileFeedback(
                playPauseBtn, 99f,
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x26 : 0x16),
                0,
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x38 : 0x24));
        playPauseBtn.setContentDescription("Пауза / Автопоказ");
        controlsRow.addView(playPauseBtn, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL, 4, 0, 4, 0));

        final TextView nextBtn = makeCompactControlBtn(act, pal, "Далее", pal.chipSurface, pal.textPrimary, 0);
        controlsRow.addView(nextBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        // Clean step card: step title + concise explanation (no redundant speaker pills or tinted tip clutter)
        LinearLayout infoCard = ColgramUiKit.makeCard(act, pal, false);

        final TextView stepTitleView = new TextView(act);
        stepTitleView.setTextColor(pal.textPrimary);
        stepTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        stepTitleView.setTypeface(AndroidUtilities.bold());
        infoCard.addView(stepTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 5));

        final TextView stepBodyView = new TextView(act);
        stepBodyView.setTextColor(pal.textSecondary);
        stepBodyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.4f);
        stepBodyView.setLineSpacing(dp(2.5f), 1.0f);
        infoCard.addView(stepBodyView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final TextView stepTipView = new TextView(act);
        stepTipView.setTextColor(pal.textSecondary);
        stepTipView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        stepTipView.setLineSpacing(dp(2f), 1.0f);
        stepTipView.setVisibility(View.GONE);
        infoCard.addView(stepTipView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        playerBody.addView(infoCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        // Calm reading auto-advance timer (6s) + automatic pause when user navigates manually
        final Runnable[] autoTickRef = new Runnable[1];
        final Runnable scheduleAutoAdvance = () -> {
            if (autoTickRef[0] != null) {
                UI_HANDLER.removeCallbacks(autoTickRef[0]);
            }
            if (!cleaned.get() && autoPlaying[0]) {
                UI_HANDLER.postDelayed(autoTickRef[0], AUTO_ADVANCE_READ_MS);
            }
        };

        final Runnable pauseAutoOnManualNav = () -> {
            autoPlaying[0] = false;
            if (autoTickRef[0] != null) {
                UI_HANDLER.removeCallbacks(autoTickRef[0]);
            }
            playPauseBtn.setImageResource(R.drawable.msg_round_play_m);
        };

        final Runnable applyStepTextAndControls = () -> {
            StepSpec st = guide.steps.get(curIndex[0]);
            stepBadgePill.setText("Шаг " + (curIndex[0] + 1) + "/" + totalSteps);
            stepTitleView.setText((curIndex[0] + 1) + ". " + st.title);
            stepBodyView.setText(st.body);
            if (!TextUtils.isEmpty(st.tip)) {
                String cleanTip = st.tip.startsWith("Совет:") ? st.tip.substring("Совет:".length()).trim() : st.tip;
                if (!TextUtils.isEmpty(cleanTip)) {
                    stepTipView.setText(cleanTip);
                    stepTipView.setVisibility(View.VISIBLE);
                } else {
                    stepTipView.setVisibility(View.GONE);
                }
            } else {
                stepTipView.setVisibility(View.GONE);
            }
            stageView.setSpeechText(st.kolitiSpeech);
            // Keep stage motion alive even when reading-timer auto-advance is paused by manual step tap
            playPauseBtn.setImageResource(autoPlaying[0] ? R.drawable.msg_round_pause_m : R.drawable.msg_round_play_m);

            for (int i = 0; i < totalSteps; i++) {
                boolean active = i == curIndex[0];
                stepPills[i].setTextColor(active ? org.colgram.core.ColgramThemePolicy.contrastInkOn(guide.accentColor) : pal.textSecondary);
                stepPills[i].setBackground(ColgramUiKit.makeRoundedBg(
                        active ? guide.accentColor : pal.chipSurface,
                        999f,
                        0,
                        0f
                ));
            }
            prevBtn.setAlpha(curIndex[0] > 0 ? 1f : 0.45f);
            nextBtn.setText(curIndex[0] + 1 < totalSteps ? "Далее" : "Повтор");
            if (curIndex[0] == totalSteps - 1) {
                markGuideSeen(act, guide.id);
            }
        };

        final int[] lastRenderedIdx = {0};
        final boolean[] firstRenderDone = {false};
        final Runnable renderStep = () -> {
            final StepSpec st = guide.steps.get(curIndex[0]);
            if (!firstRenderDone[0]) {
                firstRenderDone[0] = true;
                lastRenderedIdx[0] = curIndex[0];
                applyStepTextAndControls.run();
                stageView.setSpeechText(st.kolitiSpeech);
                stageView.setScene(st.sceneId);
                return;
            }
            int dir = curIndex[0] >= lastRenderedIdx[0] ? 1 : -1;
            lastRenderedIdx[0] = curIndex[0];
            float slide = dp(10) * dir;
            ColgramMenuChrome.Motion.animateStepCrossfade(infoCard, () -> {
                applyStepTextAndControls.run();
                if (ColgramMenuChrome.canRunRichMotion(act)) {
                    infoCard.setTranslationX(slide);
                    infoCard.animate().translationX(0f).setDuration(220L)
                            .setInterpolator(org.telegram.ui.Components.CubicBezierInterpolator.EASE_OUT_QUINT).start();
                }
            });
            ColgramMenuChrome.Motion.animateStepCrossfade(stageView, () -> {
                stageView.setSpeechText(st.kolitiSpeech);
                stageView.setScene(st.sceneId);
                if (ColgramMenuChrome.canRunRichMotion(act)) {
                    stageView.setTranslationX(slide * 0.8f);
                    stageView.animate().translationX(0f).setDuration(240L)
                            .setInterpolator(org.telegram.ui.Components.CubicBezierInterpolator.EASE_OUT_QUINT).start();
                }
            });
            ColgramMenuChrome.Motion.animatePillStateChange(stepPills[curIndex[0]], true);
        };

        autoTickRef[0] = () -> {
            if (cleaned.get() || !autoPlaying[0] || !sheet.isShowing()) return;
            curIndex[0] = (curIndex[0] + 1) % totalSteps;
            renderStep.run();
            scheduleAutoAdvance.run();
        };

        for (int i = 0; i < totalSteps; i++) {
            final int targetIdx = i;
            stepPills[i].setOnClickListener(v -> {
                pauseAutoOnManualNav.run();
                curIndex[0] = targetIdx;
                renderStep.run();
            });
        }

        prevBtn.setOnClickListener(v -> {
            if (curIndex[0] > 0) {
                pauseAutoOnManualNav.run();
                curIndex[0]--;
                renderStep.run();
            }
        });
        nextBtn.setOnClickListener(v -> {
            pauseAutoOnManualNav.run();
            curIndex[0] = (curIndex[0] + 1) % totalSteps;
            renderStep.run();
        });
        Runnable togglePlayPause = () -> {
            autoPlaying[0] = !autoPlaying[0];
            stageView.setPaused(!autoPlaying[0]);
            playPauseBtn.setImageResource(autoPlaying[0] ? R.drawable.msg_round_pause_m : R.drawable.msg_round_play_m);
            if (autoPlaying[0]) {
                scheduleAutoAdvance.run();
            } else if (autoTickRef[0] != null) {
                UI_HANDLER.removeCallbacks(autoTickRef[0]);
            }
        };
        playPauseBtn.setOnClickListener(v -> togglePlayPause.run());
        stageView.setOnClickListener(v -> togglePlayPause.run());

        // Primary CTA ("Пошаговый показ на экране") + Secondary CTA ("Все гайды (12)")
        TextView spotlightCta = ColgramUiKit.makeCtaButton(
                act, pal, "Пошаговый показ на экране",
                pal.accentPrimary, pal.onAccentPrimary, false, 0);
        spotlightCta.setOnClickListener(v -> {
            markGuideSeen(act, guide.id);
            sheet.dismiss();
            launchLiveSpotlightOnScreen(act, fragment, guide.id);
        });

        TextView hubCta = ColgramUiKit.makeCtaButton(
                act, pal, "Все гайды (" + ALL_GUIDES.size() + ")",
                pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
        hubCta.setOnClickListener(v -> {
            sheet.dismiss();
            UI_HANDLER.postDelayed(() -> {
                if (isValidActivity(act)) {
                    openGuidesHubSheet(act, fragment, rp);
                }
            }, 160L);
        });

        root.addView(ColgramUiKit.buildAdaptiveActionButtons(act, hubCta, spotlightCta, 0.9f, 1.45f),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final Runnable cleanup = () -> {
            if (!cleaned.compareAndSet(false, true)) return;
            if (autoTickRef[0] != null) {
                UI_HANDLER.removeCallbacks(autoTickRef[0]);
            }
            stageView.stopAndRelease();
            ColgramMenuChrome.Motion.cancelViewAnimations(infoCard);
            ColgramMenuChrome.Motion.cancelViewAnimations(stageView);
            ColgramMenuChrome.Motion.cancelViewAnimations(root);
            if (ColgramBuildFlags.KOLITI_ENABLED && modalSuppressed.compareAndSet(true, false)) {
                ColgramGlobalOrbController.popModalSuppression();
            }
            BottomSheet cur = activeSheetRef != null ? activeSheetRef.get() : null;
            if (cur == sheet) {
                activeSheetRef = null;
            }
        };

        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                ColgramMenuChrome.Motion.playSheetContentStagger(root);
                scheduleAutoAdvance.run();
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                cleanup.run();
            }
        });

        renderStep.run();
        if (ColgramBuildFlags.KOLITI_ENABLED && modalSuppressed.compareAndSet(false, true)) {
            ColgramGlobalOrbController.pushModalSuppression();
        }
        sheet.setCustomView(root);
        presentSheetSafely(act, fragment, sheet, cleanup);
        return sheet;
    }

    // -------------------------------------------------------------------------
    // Redesigned «Гид от Колити» Hub Sheet (Search + 6 Categories + 1-Tap «На экране»)
    // -------------------------------------------------------------------------

    private static BottomSheet openGuidesHubSheet(
            final Activity act,
            final BaseFragment fragment,
            final Theme.ResourcesProvider rp
    ) {
        if (!isValidActivity(act)) return null;
        dismissActiveSheet();
        ColgramGuideStageView.ensureRealKolitiBitmap(act);
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        final boolean[] allowHandleDismiss = {false};
        final AtomicBoolean cleaned = new AtomicBoolean(false);
        final AtomicBoolean modalSuppressed = new AtomicBoolean(false);
        final int[] selectedCategory = {CAT_ALL};
        final String[] searchQuery = {""};

        final BottomSheet sheet = new BottomSheet(act, true, rp) {
            @Override
            protected boolean canDismissWithSwipe() {
                return allowHandleDismiss[0];
            }
        };
        sheet.openInterpolator = CubicBezierInterpolator.EASE_OUT_QUINT;
        sheet.openDuration = 280;

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(16));
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        FrameLayout handleZone = new FrameLayout(act);
        handleZone.setPadding(0, dp(4), 0, dp(8));
        handleZone.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) allowHandleDismiss[0] = true;
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) allowHandleDismiss[0] = false;
            return false;
        });
        handleZone.addView(ColgramUiKit.makeDragHandle(act, pal),
                LayoutHelper.createFrame(ColgramUiKit.HANDLE_WIDTH_DP, ColgramUiKit.HANDLE_HEIGHT_DP, Gravity.CENTER));
        root.addView(handleZone, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        int seenTotal = 0;
        for (int i = 0; i < ALL_GUIDES.size(); i++) {
            if (hasSeenGuide(act, ALL_GUIDES.get(i).id)) seenTotal++;
        }

        // REAL Professor Koliti Welcome Header (44dp circular R.drawable.koliti_avatar + progress pill + close)
        LinearLayout welcomeRow = new LinearLayout(act);
        welcomeRow.setOrientation(LinearLayout.HORIZONTAL);
        welcomeRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(welcomeRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        FrameLayout kolitiAvatarWrap = createRealKolitiAvatarView(act, pal, pal.accentPrimary, 44);
        welcomeRow.addView(kolitiAvatarWrap, LayoutHelper.createLinear(44, 44, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

        LinearLayout welcomeTexts = new LinearLayout(act);
        welcomeTexts.setOrientation(LinearLayout.VERTICAL);
        welcomeRow.addView(welcomeTexts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        LinearLayout titleLine = new LinearLayout(act);
        titleLine.setOrientation(LinearLayout.HORIZONTAL);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);
        welcomeTexts.addView(titleLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView hubTitle = new TextView(act);
        hubTitle.setText("Интерактивные подсказки");
        hubTitle.setTextColor(pal.textPrimary);
        hubTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        hubTitle.setTypeface(AndroidUtilities.bold());
        hubTitle.setSingleLine(true);
        hubTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleLine.addView(hubTitle, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        int hubReadableAccent = ColgramMenuChrome.resolveReadableAccent(pal.accentPrimary, pal.cardSurface, 4.5);
        TextView progressPill = ColgramUiKit.makePillChip(
                act,
                "Пройдено " + seenTotal + "/" + ALL_GUIDES.size(),
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x28 : 0x16),
                hubReadableAccent,
                0
        );
        titleLine.addView(progressPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        TextView hubSubtitle = new TextView(act);
        hubSubtitle.setText("Выберите раздел — покажем нужные пункты прямо на экране");
        hubSubtitle.setTextColor(pal.textSecondary);
        hubSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.2f);
        hubSubtitle.setLineSpacing(dp(1.5f), 1.0f);
        hubSubtitle.setMaxLines(2);
        welcomeTexts.addView(hubSubtitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        final EditTextBoldCursor[] searchInputRef = new EditTextBoldCursor[1];
        ImageView headerCloseBtn = ColgramMenuChrome.makeSheetCloseButton(act, pal, () -> {
            if (searchInputRef[0] != null) {
                AndroidUtilities.hideKeyboard(searchInputRef[0]);
            }
            sheet.dismiss();
        });
        welcomeRow.addView(headerCloseBtn, LayoutHelper.createLinear(32, 32, Gravity.TOP));

        // Instant Search Bar (EditTextBoldCursor + search icon + clear button)
        LinearLayout searchBar = new LinearLayout(act);
        searchBar.setOrientation(LinearLayout.HORIZONTAL);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setPadding(dp(12), dp(2), dp(6), dp(2));
        searchBar.setBackground(ColgramUiKit.makeRoundedBg(
                pal.inputSurface, 14f,
                ColgramUiKit.withAlpha(pal.textPrimary, pal.dark ? 0x1A : 0x10), 0.8f));
        root.addView(searchBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42, 0, 0, 0, 10));

        ImageView searchIv = new ImageView(act);
        searchIv.setImageResource(R.drawable.msg_search);
        searchIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        searchIv.setColorFilter(pal.textSecondary, android.graphics.PorterDuff.Mode.SRC_IN);
        searchBar.addView(searchIv, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        final EditTextBoldCursor searchInput = new EditTextBoldCursor(act);
        searchInputRef[0] = searchInput;
        searchInput.setBackground(null);
        searchInput.setSingleLine(true);
        searchInput.setMaxLines(1);
        searchInput.setHint("Поиск: VPN, пауза, стикеры, кэш…");
        searchInput.setHintTextColor(pal.textSecondary);
        searchInput.setTextColor(pal.textPrimary);
        searchInput.setCursorColor(pal.accentPrimary);
        searchInput.setCursorSize(dp(18));
        searchInput.setCursorWidth(1.5f);
        searchInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        searchInput.setPadding(0, 0, dp(4), 0);
        searchBar.addView(searchInput, LayoutHelper.createLinear(0, LayoutHelper.MATCH_PARENT, 1f));

        final ImageView clearSearchBtn = new ImageView(act);
        clearSearchBtn.setImageResource(R.drawable.input_clear);
        clearSearchBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        clearSearchBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        clearSearchBtn.setColorFilter(pal.textSecondary, android.graphics.PorterDuff.Mode.SRC_IN);
        clearSearchBtn.setVisibility(View.GONE);
        clearSearchBtn.setOnClickListener(v -> {
            searchInput.setText("");
            AndroidUtilities.hideKeyboard(searchInput);
        });
        searchBar.addView(clearSearchBtn, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL));

        // 6 Horizontal Category Chips
        HorizontalScrollView chipsScroll = new HorizontalScrollView(act);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        chipsScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout chipsRow = new LinearLayout(act);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.setGravity(Gravity.CENTER_VERTICAL);
        chipsScroll.addView(chipsRow, LayoutHelper.createScroll(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT));
        root.addView(chipsScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        final TextView[] categoryChips = new TextView[HUB_CATEGORIES.length];
        for (int cIdx = 0; cIdx < HUB_CATEGORIES.length; cIdx++) {
            TextView chip = new TextView(act);
            chip.setText(HUB_CATEGORIES[cIdx]);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.2f);
            chip.setTypeface(AndroidUtilities.bold());
            chip.setSingleLine(true);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(12), dp(7), dp(12), dp(7));
            categoryChips[cIdx] = chip;
            chipsRow.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    cIdx == 0 ? 0 : 6, 0, 0, 0));
        }

        // Scrollable Hub list container (taller 0.72 * screenH for comfortable browsing)
        int screenH = AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.y > 0
                ? AndroidUtilities.displaySize.y : dp(760);
        final int maxH = Math.max(dp(260), Math.min(dp(640), (int) (screenH * 0.72f)));
        ScrollView scroll = new ScrollView(act) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int hSize = MeasureSpec.getSize(heightMeasureSpec);
                int capped = hSize > 0 ? Math.min(hSize, maxH) : maxH;
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST));
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        final LinearLayout listCol = new LinearLayout(act);
        listCol.setOrientation(LinearLayout.VERTICAL);
        listCol.setBackground(ColgramUiKit.makeRoundedBg(
                pal.cardSurface, ColgramUiKit.CARD_RADIUS_DP,
                ColgramUiKit.withAlpha(pal.textPrimary, pal.dark ? 0x14 : 0x0C), 0.75f));
        if (Build.VERSION.SDK_INT >= 21) {
            listCol.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(ColgramUiKit.CARD_RADIUS_DP));
                }
            });
            listCol.setClipToOutline(true);
        }
        scroll.addView(listCol, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        final int hubSelector = Theme.getColor(Theme.key_listSelector, rp);
        int tmpDivider = Theme.getColor(Theme.key_divider, rp);
        final int hubDivider = tmpDivider != 0 ? tmpDivider : pal.borderSubtle;
        int tmpChevron = Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon, rp);
        final int hubChevronColor = tmpChevron != 0 ? tmpChevron : pal.textSecondary;

        final Runnable updateCategoryChipsStyle = () -> {
            for (int cIdx = 0; cIdx < categoryChips.length; cIdx++) {
                boolean active = cIdx == selectedCategory[0];
                categoryChips[cIdx].setTextColor(active
                        ? org.colgram.core.ColgramThemePolicy.contrastInkOn(pal.accentPrimary)
                        : pal.textSecondary);
                categoryChips[cIdx].setBackground(ColgramUiKit.makeRoundedBg(
                        active ? pal.accentPrimary : pal.chipSurface,
                        999f,
                        active ? 0 : pal.borderSubtle,
                        active ? 0f : 0.7f));
            }
        };

        final Runnable rebuildGuideList = () -> {
            listCol.removeAllViews();
            List<GuideSpec> filtered = new ArrayList<>();
            String q = searchQuery[0] == null ? "" : searchQuery[0].trim().toLowerCase(Locale.ROOT);
            for (int i = 0; i < ALL_GUIDES.size(); i++) {
                GuideSpec g = ALL_GUIDES.get(i);
                if (selectedCategory[0] != CAT_ALL && g.category != selectedCategory[0]) {
                    continue;
                }
                if (!q.isEmpty() && !matchesGuideQuery(g, q)) {
                    continue;
                }
                filtered.add(g);
            }

            if (filtered.isEmpty()) {
                TextView emptyTv = new TextView(act);
                emptyTv.setText("По запросу «" + searchQuery[0].trim() + "» ничего не найдено.");
                emptyTv.setTextColor(pal.textSecondary);
                emptyTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                emptyTv.setGravity(Gravity.CENTER);
                emptyTv.setPadding(dp(20), dp(28), dp(20), dp(28));
                listCol.addView(emptyTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                return;
            }

            for (int i = 0; i < filtered.size(); i++) {
                final GuideSpec g = filtered.get(i);
                boolean seen = hasSeenGuide(act, g.id);

                LinearLayout card = new LinearLayout(act);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding(dp(14), dp(12), dp(14), dp(11));
                card.setBackground(Theme.createSelectorDrawable(hubSelector, Theme.RIPPLE_MASK_ALL));

                // Top info row: icon + title/summary + chevron
                LinearLayout topRow = new LinearLayout(act);
                topRow.setOrientation(LinearLayout.HORIZONTAL);
                topRow.setGravity(Gravity.CENTER_VERTICAL);
                card.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                FrameLayout iconBadge = ColgramUiKit.makeIconBadge(
                        act, g.iconRes, g.accentColor,
                        ColgramUiKit.withAlpha(g.accentColor, pal.dark ? 0x26 : 0x16),
                        0
                );
                topRow.addView(iconBadge, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

                LinearLayout texts = new LinearLayout(act);
                texts.setOrientation(LinearLayout.VERTICAL);
                topRow.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

                TextView titleTv = new TextView(act);
                titleTv.setText(g.title);
                titleTv.setTextColor(pal.textPrimary);
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
                titleTv.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
                texts.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                TextView subTv = new TextView(act);
                subTv.setText(g.shortSummary);
                subTv.setTextColor(pal.textSecondary);
                subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.3f);
                subTv.setMaxLines(2);
                subTv.setEllipsize(TextUtils.TruncateAt.END);
                subTv.setLineSpacing(dp(1.5f), 1.0f);
                texts.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

                ImageView chevronIv = new ImageView(act);
                chevronIv.setImageResource(R.drawable.msg_arrowright);
                chevronIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                chevronIv.setColorFilter(hubChevronColor, android.graphics.PorterDuff.Mode.SRC_IN);
                chevronIv.setAlpha(0.55f);
                topRow.addView(chevronIv, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 6, 0, 0, 0));

                // Action footer row inside card: quiet step count / status + single 1-tap «На экране» button
                LinearLayout actionRow = new LinearLayout(act);
                actionRow.setOrientation(LinearLayout.HORIZONTAL);
                actionRow.setGravity(Gravity.CENTER_VERTICAL);
                card.addView(actionRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 48, 8, 0, 0));

                int pillColor = seen ? pal.semanticEmerald : g.accentColor;
                int pillTextColor = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                        pillColor,
                        pal.cardSurface,
                        ColgramMenuChrome.resolveThemeAccentFallback(true),
                        ColgramMenuChrome.resolveThemeAccentFallback(false),
                        4.5);
                TextView pill = new TextView(act);
                pill.setText(seen ? "Пройден" : formatStepCountRu(g.steps.size()));
                pill.setTextColor(seen ? pillTextColor : pal.textSecondary);
                pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                pill.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
                pill.setSingleLine(true);
                actionRow.addView(pill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));

                View spacer = new View(act);
                actionRow.addView(spacer, LayoutHelper.createLinear(0, 1, 1f));

                TextView liveTourBtn = new TextView(act);
                liveTourBtn.setText("На экране");
                liveTourBtn.setTextColor(org.colgram.core.ColgramThemePolicy.contrastInkOn(g.accentColor));
                liveTourBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.8f);
                liveTourBtn.setTypeface(AndroidUtilities.bold());
                liveTourBtn.setSingleLine(true);
                liveTourBtn.setGravity(Gravity.CENTER);
                liveTourBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
                liveTourBtn.setBackground(ColgramUiKit.makeRoundedBg(g.accentColor, 999f, 0, 0f));
                ColgramMenuChrome.Motion.attachPremiumRipple(liveTourBtn, g.accentColor, 999f);
                liveTourBtn.setOnClickListener(v -> {
                    AndroidUtilities.hideKeyboard(searchInput);
                    markGuideSeen(act, g.id);
                    sheet.dismiss();
                    launchLiveSpotlightOnScreen(act, fragment, g.id);
                });
                actionRow.addView(liveTourBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

                card.setOnClickListener(v -> {
                    AndroidUtilities.hideKeyboard(searchInput);
                    sheet.dismiss();
                    UI_HANDLER.postDelayed(() -> {
                        if (isValidActivity(act)) {
                            openGuidePlayerSheet(act, fragment, rp, g, 0);
                        }
                    }, 150L);
                });
                listCol.addView(card, LayoutHelper.createLinear(
                        LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                if (i < filtered.size() - 1) {
                    View sep = new View(act);
                    sep.setBackgroundColor(hubDivider);
                    listCol.addView(sep, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 62, 0, 0, 0));
                }
            }
        };

        for (int cIdx = 0; cIdx < categoryChips.length; cIdx++) {
            final int targetCat = cIdx;
            categoryChips[cIdx].setOnClickListener(v -> {
                if (selectedCategory[0] == targetCat) return;
                selectedCategory[0] = targetCat;
                updateCategoryChipsStyle.run();
                ColgramMenuChrome.Motion.animatePillStateChange(categoryChips[targetCat], true);
                rebuildGuideList.run();
            });
        }

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                String txt = s == null ? "" : s.toString();
                searchQuery[0] = txt;
                clearSearchBtn.setVisibility(TextUtils.isEmpty(txt) ? View.GONE : View.VISIBLE);
                rebuildGuideList.run();
            }
        });

        updateCategoryChipsStyle.run();
        rebuildGuideList.run();

        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f, 0, 0, 0, 12));

        TextView closeBtn = ColgramUiKit.makeCtaButton(
                act, pal, "Закрыть",
                pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
        closeBtn.setOnClickListener(v -> {
            AndroidUtilities.hideKeyboard(searchInput);
            sheet.dismiss();
        });
        root.addView(closeBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final Runnable cleanup = () -> {
            if (!cleaned.compareAndSet(false, true)) return;
            AndroidUtilities.hideKeyboard(searchInput);
            if (ColgramBuildFlags.KOLITI_ENABLED && modalSuppressed.compareAndSet(true, false)) {
                ColgramGlobalOrbController.popModalSuppression();
            }
            BottomSheet cur = activeSheetRef != null ? activeSheetRef.get() : null;
            if (cur == sheet) {
                activeSheetRef = null;
            }
        };
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                ColgramMenuChrome.Motion.playSheetContentStagger(root);
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                ColgramMenuChrome.Motion.cancelViewAnimations(root);
                cleanup.run();
            }
        });

        if (ColgramBuildFlags.KOLITI_ENABLED && modalSuppressed.compareAndSet(false, true)) {
            ColgramGlobalOrbController.pushModalSuppression();
        }
        sheet.setCustomView(root);
        presentSheetSafely(act, fragment, sheet, cleanup);
        return sheet;
    }

    private static boolean matchesGuideQuery(GuideSpec g, String q) {
        if (g.title.toLowerCase(Locale.ROOT).contains(q)) return true;
        if (g.shortSummary.toLowerCase(Locale.ROOT).contains(q)) return true;
        if (g.keywords.contains(q)) return true;
        for (int i = 0; i < g.steps.size(); i++) {
            StepSpec st = g.steps.get(i);
            if (st.title != null && st.title.toLowerCase(Locale.ROOT).contains(q)) return true;
            if (st.body != null && st.body.toLowerCase(Locale.ROOT).contains(q)) return true;
            if (st.kolitiSpeech != null && st.kolitiSpeech.toLowerCase(Locale.ROOT).contains(q)) return true;
        }
        return false;
    }

    private static FrameLayout createRealKolitiAvatarView(
            Context ctx,
            ColgramAeroStyler.Palette pal,
            int ringAccent,
            int sizeDp
    ) {
        FrameLayout ring = new FrameLayout(ctx);
        ring.setPadding(dp(2), dp(2), dp(2), dp(2));
        ring.setBackground(ColgramUiKit.makeRoundedBg(
                0xFF4A0000,
                999f,
                ColgramUiKit.withAlpha(ringAccent != 0 ? ringAccent : 0xFFF5B72F, pal.dark ? 0xCC : 0xAA),
                1.5f));

        ImageView iv = new ImageView(ctx);
        iv.setImageResource(R.drawable.koliti_avatar);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setColorFilter(null);
        if (Build.VERSION.SDK_INT >= 21) {
            iv.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setOval(0, 0, view.getWidth(), view.getHeight());
                }
            });
            iv.setClipToOutline(true);
        }
        ring.addView(iv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        return ring;
    }

    // -------------------------------------------------------------------------
    // Live On-Screen Spotlight Launcher (Exact Category Match or Auto-Navigate)
    // -------------------------------------------------------------------------

    private static void launchLiveSpotlightOnScreen(Activity act, BaseFragment currentFragment, String guideId) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        BaseFragment host = currentFragment;
        if (host == null) {
            try {
                host = LaunchActivity.getSafeLastFragment();
            } catch (Throwable ignored) {}
        }
        if (host == null) return;

        if (isMatchingTargetFragment(host, guideId)) {
            final BaseFragment target = host;
            UI_HANDLER.postDelayed(() -> {
                if (isValidFragment(target)) {
                    ColgramSpotlightOverlay.startForGuide(target, guideId);
                }
            }, 190L);
            return;
        }

        // Open the exact matching Colgram screen (or exact Settings category) and summon Professor Koliti there!
        BaseFragment nextScreen = createTargetFragmentForGuide(guideId);
        if (nextScreen != null && host.getParentLayout() != null) {
            try {
                if (GUIDE_VPN.equals(guideId)) {
                    ColgramProxyManager.populateSharedConfigProxies();
                }
                if (host.presentFragment(nextScreen)) {
                    final BaseFragment presented = nextScreen;
                    UI_HANDLER.postDelayed(() -> {
                        if (isValidFragment(presented)) {
                            ColgramSpotlightOverlay.startForGuide(presented, guideId);
                        }
                    }, 430L);
                    return;
                }
            } catch (Throwable ignored) {}
        }

        final BaseFragment fallback = host;
        UI_HANDLER.postDelayed(() -> {
            if (isValidFragment(fallback)) {
                ColgramSpotlightOverlay.startForGuide(fallback, guideId);
            }
        }, 200L);
    }

    private static boolean isMatchingTargetFragment(BaseFragment fragment, String guideId) {
        if (fragment == null || TextUtils.isEmpty(guideId)) return false;
        String cls = fragment.getClass().getSimpleName();
        switch (guideId) {
            case GUIDE_COLEMAILER:
                return "ColgramBroadcastActivity".equals(cls);
            case GUIDE_VPN:
                return "ProxyListActivity".equals(cls);
            case GUIDE_FAKECHAT:
                return "ColgramFakeChatActivity".equals(cls) || "ColgramFakeChatListActivity".equals(cls);
            case GUIDE_PRIVACY:
                return fragment instanceof ColgramSettingsActivity
                        && ((ColgramSettingsActivity) fragment).getCategory() == ColgramSettingsActivity.CATEGORY_PRIVACY;
            case GUIDE_LOCAL_PROFILE:
                return "ColgramLocalProfileActivity".equals(cls);
            case GUIDE_PLUGINS:
                return "ColgramPluginsActivity".equals(cls);
            case GUIDE_NEWS:
                return "ColgramNewsFeedActivity".equals(cls);
            case GUIDE_CHATS_FILTERS:
                return fragment instanceof ColgramSettingsActivity
                        && ((ColgramSettingsActivity) fragment).getCategory() == ColgramSettingsActivity.CATEGORY_CHATS;
            case GUIDE_BATTERY_BACKUP:
                return fragment instanceof ColgramSettingsActivity
                        && ((ColgramSettingsActivity) fragment).getCategory() == ColgramSettingsActivity.CATEGORY_TOOLS;
            case GUIDE_DESIGN_BARS:
                return fragment instanceof ColgramSettingsActivity
                        && ((ColgramSettingsActivity) fragment).getCategory() == ColgramSettingsActivity.CATEGORY_APPEARANCE;
            case GUIDE_PREMIUM:
                return "ColgramPremiumActivity".equals(cls);
            case GUIDE_UPDATES:
                return "ColgramVersionsActivity".equals(cls);
            default:
                return false;
        }
    }

    private static BaseFragment createTargetFragmentForGuide(String guideId) {
        if (TextUtils.isEmpty(guideId)) return null;
        switch (guideId) {
            case GUIDE_COLEMAILER:
                return new ColgramBroadcastActivity();
            case GUIDE_VPN:
                return new ProxyListActivity();
            case GUIDE_FAKECHAT:
                return new ColgramFakeChatListActivity();
            case GUIDE_PRIVACY:
                return ColgramSettingsActivity.forCategory(ColgramSettingsActivity.CATEGORY_PRIVACY);
            case GUIDE_LOCAL_PROFILE:
                return new ColgramLocalProfileActivity();
            case GUIDE_PLUGINS:
                return new ColgramPluginsActivity();
            case GUIDE_NEWS:
                return new ColgramNewsFeedActivity();
            case GUIDE_CHATS_FILTERS:
                return ColgramSettingsActivity.forCategory(ColgramSettingsActivity.CATEGORY_CHATS);
            case GUIDE_BATTERY_BACKUP:
                return ColgramSettingsActivity.forCategory(ColgramSettingsActivity.CATEGORY_TOOLS);
            case GUIDE_DESIGN_BARS:
                return ColgramSettingsActivity.forCategory(ColgramSettingsActivity.CATEGORY_APPEARANCE);
            case GUIDE_PREMIUM:
                return new ColgramPremiumActivity();
            case GUIDE_UPDATES:
                return new ColgramVersionsActivity();
            default:
                return null;
        }
    }

    private static String formatStepCountRu(int count) {
        int mod100 = Math.abs(count) % 100;
        int mod10 = mod100 % 10;
        if (mod100 >= 11 && mod100 <= 14) return count + " шагов";
        if (mod10 == 1) return count + " шаг";
        if (mod10 >= 2 && mod10 <= 4) return count + " шага";
        return count + " шагов";
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static TextView makeCompactControlBtn(Context ctx, ColgramAeroStyler.Palette pal,
                                                  String label, int bg, int textCol, int stroke) {
        TextView btn = new TextView(ctx);
        btn.setText(label);
        btn.setTextColor(textCol);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        btn.setTypeface(AndroidUtilities.bold());
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setPadding(dp(9), dp(7), dp(9), dp(7));
        ColgramMenuChrome.attachTactileFeedback(btn, 999f, bg, stroke,
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2A : 0x18));
        return btn;
    }

    private static Activity resolveActivity(Context context, BaseFragment fragment) {
        if (fragment != null && fragment.getParentActivity() != null) {
            Activity a = fragment.getParentActivity();
            if (!a.isFinishing() && !a.isDestroyed()) return a;
        }
        if (context instanceof Activity) {
            Activity a = (Activity) context;
            if (!a.isFinishing() && !a.isDestroyed()) return a;
        }
        if (context != null) {
            Activity a = AndroidUtilities.findActivity(context);
            if (a != null && !a.isFinishing() && !a.isDestroyed()) return a;
        }
        try {
            Activity a = LaunchActivity.instance;
            if (a != null && !a.isFinishing() && !a.isDestroyed()) return a;
        } catch (Throwable ignored) {}
        return null;
    }

    private static void dismissActiveSheet() {
        BottomSheet prev = activeSheetRef != null ? activeSheetRef.get() : null;
        activeSheetRef = null;
        if (prev != null) {
            try {
                if (prev.isShowing()) {
                    prev.dismiss();
                }
            } catch (Throwable ignored) {}
        }
    }

    private static boolean isValidActivity(Activity act) {
        return act != null && !act.isFinishing() && !act.isDestroyed();
    }

    private static boolean isValidFragment(BaseFragment fragment) {
        return fragment != null && !fragment.isFinishing() && !fragment.isFinished
                && isValidActivity(fragment.getParentActivity());
    }

    private static void presentSheetSafely(Activity act, BaseFragment fragment, BottomSheet sheet, Runnable cleanup) {
        if (!isValidActivity(act)) {
            cleanup.run();
            return;
        }
        activeSheetRef = new WeakReference<>(sheet);
        try {
            if (fragment != null && !fragment.isFinishing() && fragment.getParentLayout() != null
                    && fragment.getParentActivity() == act) {
                Dialog shown = fragment.showDialog(sheet, true, d -> cleanup.run());
                if (shown != null) {
                    return;
                }
            }
            sheet.setOnDismissListener(d -> cleanup.run());
            sheet.show();
        } catch (Throwable err) {
            FileLog.e(err);
            cleanup.run();
        }
    }

    private static int dp(float value) {
        return AndroidUtilities.dp(value);
    }
}

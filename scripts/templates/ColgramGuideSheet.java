package org.telegram.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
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
import org.telegram.ui.Components.LayoutHelper;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ColgramGuideSheet — flagship animated interactive walkthrough sheet & 6-guide hub for Colgram.
 *
 * Hosts ColgramGuideStageView (60fps Canvas demos, 0 video bloat), step indicator pills,
 * 3.5s play/pause auto-advance, Prev/Next navigation, concise Russian instructions, and a
 * primary CTA launching live ColgramSpotlightOverlay coachmarks directly over the active screen.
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

    public static final long AUTO_ADVANCE_MS = 3500L;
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
        public final List<StepSpec> steps;

        GuideSpec(String id, String title, String shortSummary, int iconRes, int accentColor, List<StepSpec> steps) {
            this.id = id;
            this.title = title;
            this.shortSummary = shortSummary;
            this.iconRes = iconRes;
            this.accentColor = accentColor;
            this.steps = Collections.unmodifiableList(steps);
        }
    }

    private static final List<GuideSpec> ALL_GUIDES = Collections.unmodifiableList(Arrays.asList(
            // 1. Рассылка Colemailer
            new GuideSpec(
                    GUIDE_COLEMAILER,
                    "Рассылка Colemailer",
                    "Папки и чаты, шаблон с переменными, интервалы анти-флуд и !инструкция в Избранном",
                    R.drawable.msg_send,
                    ColgramMenuChrome.COLOR_CYAN,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_FOLDERS,
                                    "Выберите папки или чаты",
                                    "Включите нужные папки Telegram или откройте «Включить / исключить чаты вручную», чтобы собрать точный список получателей.",
                                    "Фильтры ниже автоматически исключат ботов, архив и каналы только для чтения.",
                                    "guide_colemailer_include", 0, "Включить / исключить чаты",
                                    "Нажмите на выбор чатов или «Далее»",
                                    "Смотрите сюда: отметьте нужные папки — лишних ботов и архив я уберу сам!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_TEMPLATE,
                                    "Задайте текст и интервал",
                                    "Напишите шаблон с переменными {first_name}, {name}, {time}, приложите медиа и настройте джиттер-паузу (напр. 2–6 сек) против FloodWait.",
                                    "Перед первым запуском проверьте список через «Пробный прогон (Dry-Run)».",
                                    "guide_colemailer_template", 0, "Текст шаблона",
                                    "Нажмите для редактирования текста",
                                    "Подставьте {first_name} и мягкую паузу 2–6 сек — сообщения уйдут без FloodWait."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_BANG,
                                    "Команда !инструкция в Избранном",
                                    "Включите команды и отправьте !инструкция себе в «Избранное» — управляйте папками, текстом и стартом прямо из чата.",
                                    "Безопасно: команды срабатывают строго в вашем «Избранном».",
                                    "guide_colemailer_commands", 0, "Управление командами",
                                    "Включите команды или нажмите «Далее»",
                                    "Напишите !инструкция в Избранном — сможете запускать рассылки прямо из чата!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_RUN,
                                    "Запустите и ставьте на паузу без удаления",
                                    "Чтобы остановить рассылку без удаления — нажмите «Пауза» в меню ⋮ чата или выключите тумблер в ColeMailer: рассылка сохранится, её можно снова включить, изменить или удалить.",
                                    "Над открытым чатом с активной рассылкой также видна быстрая кнопка «Пауза» — 1 тап и отправка на паузе.",
                                    "guide_colemailer_start", 1, "Запустить рассылку",
                                    "Нажмите на иконку запуска в шапке",
                                    "Один тап по «Пауза» остановит отправку — настройки сохранятся, ничего не пропадёт!"
                            )
                    )
            ),

            // 2. Обход блокировок и VPN
            new GuideSpec(
                    GUIDE_VPN,
                    "Обход блокировок и VPN",
                    "Локальный обход только для Telegram vs VPN для всех приложений vs Подписки и WARP",
                    R.drawable.outline_shield_check,
                    ColgramMenuChrome.COLOR_EMERALD,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_LOCAL,
                                    "Локальный обход DPI (по умолчанию)",
                                    "Работает на вашем интернете только внутри Telegram: режет DPI-блокировки без сторонних серверов и без просадки скорости.",
                                    "Нажмите на карточку телеметрии, чтобы мгновенно обновить RTT и статус маршрута.",
                                    "guide_vpn_local", 0, "Локальный слой",
                                    "Локальный обход активен автоматически",
                                    "Локальный обход DPI уже работает автоматически — быстрый, без VPN и потери скорости!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_SYSTEM,
                                    "VPN для всех приложений",
                                    "Переключатель «Обход для всех приложений» поднимает системный VPN-туннель Android для браузера, YouTube и любых других программ.",
                                    "Включайте, когда нужен свободный доступ не только в Telegram, но и в браузере.",
                                    "guide_vpn_system", 0, "Обход для всех приложений",
                                    "Нажмите, чтобы включить системный обход",
                                    "Нужен обход для YouTube и браузера? Переключите этот тумблер — всё пойдёт через щит!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_SUBS,
                                    "Подписки (VLESS/Hysteria) и WARP",
                                    "Импортируйте ссылку подписки или ключ для выбора страны и быстрого переключения узлов — либо включите встроенный Cloudflare WARP в 1 тап.",
                                    "Обычный прокси автоматически отключается при активации WARP.",
                                    "guide_vpn_sub_import", 0, "Импорт VPN-подписки",
                                    "Нажмите для импорта подписки или ключа",
                                    "Вставьте ссылку подписки VLESS/Hysteria или включите Cloudflare WARP одной кнопкой."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_ROUTING,
                                    "Отдельные маршруты и телеметрия",
                                    "Настройте отдельные маршруты для звонков и встроенного браузера и следите за пингом и активным профилем в карточке телеметрии.",
                                    "Зелёный пульсирующий щит в телеметрии означает стабильный активный канал.",
                                    "guide_vpn_calls", 0, "Звонки",
                                    "Выберите маршрут для звонков или «Готово»",
                                    "Следите за живым щитом телеметрии: зелёный пульс — канал стабилен и защищён!"
                            )
                    )
            ),

            // 3. Фейк-чат (Песочница)
            new GuideSpec(
                    GUIDE_FAKECHAT,
                    "Фейк-чат (Песочница)",
                    "Перенос чата, редактирование, мультивыделение сообщений, свайп-ответ и режим без палева",
                    R.drawable.msg_secret,
                    ColgramMenuChrome.COLOR_CRIMSON,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_CREATE,
                                    "Создайте или перенесите чат",
                                    "Создайте новый локальный диалог с нуля или перенесите историю из реального чата. Обои и тема наследуются, 0 байт уходит в сеть.",
                                    "Реальный собеседник никогда не узнает о песочнице — всё хранится строго на телефоне.",
                                    "guide_fakechat_create", 0, "Создать",
                                    "Нажмите, чтобы создать фейк-чат",
                                    "Создайте диалог с нуля или импортируйте реальный — в сеть не уйдёт ни байта!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_SWIPE,
                                    "Выделение, правка, эмоции и свайп-ответ",
                                    "Зажмите сообщение для мультивыделения (копировать, сменить сторону, удалить), тапните для меню правок и Premium-реакций или свайпните влево для ответа.",
                                    "В Фейк-чате открыты ВСЕ Premium-эмодзи и кастомные реакции без подписки!",
                                    "guide_fakechat_list", 0, "Фейк-чат",
                                    "Откройте чат, тапните или зажмите сообщение",
                                    "Тапните сообщение для правки и реакций или свайпните влево — как в настоящем чате!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_HOLD_SEND,
                                    "Смена отправителя удержанием Отправить",
                                    "Зажмите кнопку отправки или переключите сторону в панели ввода, чтобы писать «От себя» или «От собеседника» — вместе с Premium-эмодзи.",
                                    "Зажмите скрепку для локальной отправки фото, кружков и файлов от нужной стороны.",
                                    "guide_fakechat_send", 0, "Отправить",
                                    "Удерживайте кнопку Отправить внутри чата",
                                    "Удерживайте кнопку Отправить, чтобы мгновенно писать от лица собеседника!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_STEALTH,
                                    "Режим без палева",
                                    "Включите «Режим без палева» в меню чата (⋮), чтобы скрыть метку песочницы — интерфейс станет неотличим от обычного диалога Telegram.",
                                    "Выйти из режима можно в любой момент через меню чата (⋮).",
                                    "guide_fakechat_stealth", 0, "без палева",
                                    "Переключается в меню (⋮) внутри фейк-чата",
                                    "Включите «Режим без палева» в меню ⋮ — и экран выглядит 1 в 1 как реальный чат!"
                            )
                    )
            ),

            // 4. Невидимка и Анти-удаление
            new GuideSpec(
                    GUIDE_PRIVACY,
                    "Невидимка и Анти-удаление",
                    "Призрачный режим, сохранение удалённых постов по чатам и каналам, история правок и защита упоминаний",
                    R.drawable.msg_viewchats,
                    ColgramMenuChrome.COLOR_INDIGO,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_GHOST,
                                    "Режим призрака (Невидимка)",
                                    "Отключает отправку статуса прочтения, «печатает…» и выхода в сеть. Удобно включать в 1 тап через верхнюю панель QuickBar.",
                                    "При отправке сообщения вы можете выбрать, читать ли диалог.",
                                    "guide_privacy_ghost", 0, "призрака",
                                    "Включите режим призрака здесь или в QuickBar",
                                    "Включите Невидимку — читайте сообщения и истории, оставаясь оффлайн!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_ANTIDELETE,
                                    "Анти-удаление по чатам и каналам",
                                    "Перехватывает удалённые сообщения и посты, отмечая их аккуратным бейджем. Можно настроить исключения отдельно для ЛС, групп и каналов.",
                                    "Удалённые сообщения хранятся только в вашей локальной базе.",
                                    "guide_privacy_antidelete", 0, "Анти-удаление",
                                    "Настройте сохранение удалённых сообщений",
                                    "Собеседник удалил сообщение? Оно останется у вас в локальном сейфе с меткой!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_EDIT_HISTORY,
                                    "История изменений текста и медиа",
                                    "Если собеседник отредактировал текст или подменил фото/видео, нажмите на сообщение → «История изменений», чтобы увидеть все предыдущие версии.",
                                    "Изменённые фрагменты подсвечиваются наглядным diff-сравнением.",
                                    "guide_privacy_history", 0, "История",
                                    "Хранит все версии правок и замен медиа",
                                    "Нажмите на изменённое сообщение → История правок покажет, что было до правки."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_MENTIONS,
                                    "Защита упоминаний и Анти-реакции",
                                    "Скрывайте навязчивые реакции и бейджи @упоминаний глобально, для целой папки (долгий тап по вкладке) или в конкретном чате через (⋮).",
                                    "Помогает полностью убрать лишний шум в больших группах.",
                                    "guide_privacy_reactions", 0, "реакц",
                                    "Переключайте глобально или в меню чата (⋮)",
                                    "Уберите лишний шум и реакции глобально, для целой папки или одного чата."
                            )
                    )
            ),

            // 5. Локальный профиль и подарки
            new GuideSpec(
                    GUIDE_LOCAL_PROFILE,
                    "Локальный профиль и подарки",
                    "Коллекционные NFT-подарки в шапке, значки Premium/галочки и оформление профиля локально",
                    R.drawable.menu_stars_gift,
                    ColgramMenuChrome.COLOR_AMBER,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_TOGGLE,
                                    "Включите локальный предпросмотр",
                                    "Активируйте главный переключатель — всё оформление и подарки применяются мгновенно и видны только на вашем устройстве.",
                                    "Никаких запросов на сервер Telegram; выключение всё возвращает назад.",
                                    "guide_profile_master", 0, "Включить локальное оформление",
                                    "Включите главный тумблер оформления",
                                    "Включите этот тумблер — профиль мгновенно преобразится локально без рисков!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_GIFTS,
                                    "Добавьте подарки и NFT в шапку",
                                    "Добавляйте реальные подарки из «Каталога Telegram» в 1 тап, собирайте NFT в конструкторе или превращайте любой анимированный стикер в подарок.",
                                    "Закрепите до 12 подарков — они будут плавать вокруг аватара.",
                                    "guide_profile_catalog", 0, "Каталог подарков Telegram",
                                    "Откройте каталог или конструктор NFT",
                                    "Выберите до 12 подарков из каталога — они красиво поплывут вокруг аватара!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_BADGES,
                                    "Настройте значки и статус",
                                    "Включите локальную звезду Telegram Premium, официальную или кастомную галочку верификации, эмодзи-статус и рейтинг звёзд.",
                                    "Можно надеть локальный NFT-подарок прямо как эмодзи-статус.",
                                    "guide_profile_badges", 0, "Локальная звезда",
                                    "Включите звезду Premium или галочку ниже",
                                    "Наденьте звезду Premium, галочку или NFT-статус прямо на свой профиль!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_THEME,
                                    "Оформите шапку и сделайте бэкап",
                                    "Выберите одну из 24 палитр Telegram или свой HEX-градиент для шапки профиля и сохраните конфиг в JSON одной кнопкой.",
                                    "Нажмите «Открыть мой профиль», чтобы оценить результат 1:1.",
                                    "guide_profile_color", 0, "Цвет фона шапки",
                                    "Выберите цвет шапки или откройте профиль",
                                    "Подберите идеальный градиент шапки и сразу оцените профиль 1 в 1!"
                            )
                    )
            ),

            // 6. Плагины Colgram
            new GuideSpec(
                    GUIDE_PLUGINS,
                    "Плагины Colgram",
                    "Встроенные инструменты, онлайн-каталог расширений и установка своих .py / .plugin модулей",
                    R.drawable.msg_customize,
                    ColgramMenuChrome.COLOR_VIOLET,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_BUILTIN,
                                    "Встроенные модули без лагов",
                                    "Рассыльщик, Автоответчик, Ключевые слова, Журнал и .export встроены в ядро Colgram и включаются мгновенно без запуска интерпретатора.",
                                    "Нажмите на «Автоответчик» или «Ключевые слова» для настройки.",
                                    "guide_plugins_builtin", 0, "Автоответчик",
                                    "Включите встроенные инструменты в 1 тап",
                                    "Встроенные модули работают нативно и без задержек — включайте в 1 тап!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_CATALOG,
                                    "Установка из каталога расширений",
                                    "Пролистайте вниз к «Каталогу расширений» и нажмите на любой плагин — Colgram скачает и активирует его автоматически.",
                                    "Даже без сети доступен встроенный офлайн-набор расширений.",
                                    "guide_plugins_catalog", 0, "Каталог расширений",
                                    "Прокрутите к каталогу и выберите плагин",
                                    "Тапните любой плагин из каталога — он сам скачается и сразу заработает!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_INSTALL,
                                    "Свой .py код, ссылка или файл",
                                    "Нажмите «+» в шапке или пункты «Новый плагин», «По ссылке», «Из файла», чтобы загрузить любой .py / .plugin модуль.",
                                    "Поддерживается выбор файлов через безопасный системный SAF-пикер.",
                                    "guide_plugins_add", 104, "Установить по ссылке",
                                    "Нажмите «+» в шапке для добавления плагина",
                                    "Жмите «+» вверху, чтобы добавить свой Python-плагин файлом или ссылкой."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_MANAGE,
                                    "Настройки и редактирование долгим тапом",
                                    "Зажмите установленный пользовательский плагин, чтобы открыть его UI-настройки, отредактировать Python-код или удалить файл.",
                                    "Кнопка обновления (↻) в шапке подгрузит свежие плагины из каталога.",
                                    "guide_plugins_refresh", 103, "Новый плагин",
                                    "Долгий тап по плагину открывает меню",
                                    "Зажмите установленный плагин — откроется редактор кода и настройки!"
                            )
                    )
            ),

            // 7. Новости как в Telegram Premium
            new GuideSpec(
                    GUIDE_NEWS,
                    "Новости как в Telegram Premium",
                    "Вкладки «Для Вас» и «Добавлены», компактный дайджест, автоперевод и быстрый кэш",
                    R.drawable.msg_channel,
                    ColgramMenuChrome.COLOR_BLUE,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_NEWS_TABS,
                                    "Вкладки «Для Вас» и «Добавлены»",
                                    "Лента мгновенно открывается из локального кэша без пустых экранов. Переключайтесь между общей лентой «Для Вас» и своей подборкой «Добавлены».",
                                    "Избранные каналы и вкладку по умолчанию можно задать в «Настройки Colgram → Новости и лента».",
                                    "guide_news_tabs", 0, "Добавлены",
                                    "Переключатель вкладок в верхней панели",
                                    "Капсула вверху плавно переключает общую ленту «Для Вас» и ваши «Добавлены»!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_NEWS_COMPACT,
                                    "Компактный дайджест и полный вид",
                                    "Нажмите кнопку раскрытия в правом верхнем углу ленты, чтобы переключаться между компактными строками как в Telegram Premium и полным чтением постов.",
                                    "Тап по любой публикации откроет её прямо в оригинальном канале.",
                                    "guide_news_compact", 0, "Компактный",
                                    "Нажмите ⤢ для смены режима отображения",
                                    "Кнопка ⤢ в углу переключает компактный дайджест и полные карточки постов."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_NEWS_TRANSLATE,
                                    "Автоперевод иностранных постов",
                                    "Если в ленте встречаются каналы на других языках, нажмите «Переводить» на встроенном баннере — Colgram переведёт тексты прямо в ленте.",
                                    "Автоперевод можно включить на постоянной основе в настройках раздела «Новости и лента».",
                                    "guide_news_translate", 0, "Автоперевод",
                                    "Включите автоперевод одним тапом",
                                    "Один тап по «Переводить» — и все зарубежные новости читаются на русском!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_NEWS_FILTER,
                                    "Поиск, фильтры и скрытие шумных каналов",
                                    "Используйте строку поиска под шапкой для мгновенной фильтрации, а кнопку слайдеров слева — чтобы добавить нужные каналы или скрыть лишние.",
                                    "Скрытые каналы и кэш ленты легко сбросить в «Настройки Colgram → Новости и лента».",
                                    "guide_news_filter", 0, "Новости",
                                    "Кнопка фильтров открывает настройку каналов",
                                    "Слайдеры слева добавляют любимые каналы и убирают шумные из вашей ленты!"
                            )
                    )
            ),

            // 8. Антипинг, антиреакции и блокировка рекламы
            new GuideSpec(
                    GUIDE_CHATS_FILTERS,
                    "Антипинг, антиреакции и реклама",
                    "Защита от спам-упоминаний, скрытие реакций, блокировка рекламы и цвет выделения сообщений",
                    R.drawable.msg_policy,
                    ColgramMenuChrome.COLOR_ROSE,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_CHATS_ANTIPING,
                                    "Анти-пинг в больших группах",
                                    "Отключите шумные @упоминания от незнакомцев в группах 100+ участников и сворачивайте цепочки спам-пингов автоматически.",
                                    "Настройка находится в «Настройки Colgram → Чаты и сообщения».",
                                    "guide_chats_antiping", 0, "Анти-пинг",
                                    "Включите защиту от спам-пингов",
                                    "Включите Анти-пинг — чужие спам-упоминания в больших чатах больше не побеспокоят!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_CHATS_ANTIREACTIONS,
                                    "Анти-реакции: глобально, папка или чат",
                                    "Скрывайте навязчивые реакции сразу везде, для выбранной папки (долгий тап по вкладке) или точечно в меню чата (⋮).",
                                    "Можно оставить реакции только в личных диалогах и убрать в каналах.",
                                    "guide_chats_antireactions", 0, "Анти-реакции",
                                    "Настройте правила скрытия реакций",
                                    "Убирайте мусорные реакции в каналах, оставляя их только в личных переписках."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_CHATS_ADBLOCK,
                                    "Блокировщик рекламы Telegram",
                                    "Вырезает спонсорские посты в каналах, промо-диалоги и встроенную видеорекламу без подписки Premium.",
                                    "Работает сразу при старте и очищает уже закэшированные рекламные блоки.",
                                    "guide_chats_adblock", 0, "Блокировать рекламу",
                                    "Убедитесь, что блокировщик рекламы включён",
                                    "Реклама в каналах, поиске и видеоплеере вырезается автоматически и бесплатно!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_CHATS_SELECTION_ACCENT,
                                    "Цвет кружка выделения сообщений",
                                    "При выделении сообщений кружок с галочкой всегда повторяет акцент вашей темы Telegram (алый, фиолетовый, синий и т.д.) вместо старого зелёного.",
                                    "Вы можете выбрать свой цвет кружка в «Интерфейс и внешний вид».",
                                    "guide_chats_selection_circle", 0, "Цвет кружка выделения",
                                    "Выберите «Акцент темы» или свой цвет",
                                    "Все кнопки и кружки выделения теперь точно повторяют ваш любимый акцент!"
                            )
                    )
            ),

            // 9. Оптимизация батареи, трафика, Бесконечное хранилище и бэкап
            new GuideSpec(
                    GUIDE_BATTERY_BACKUP,
                    "Батарея, трафик, облако и бэкап",
                    "Энергосбережение без нагрева, экономия трафика, Бесконечное хранилище и перенос настроек",
                    R.drawable.msg_download,
                    ColgramMenuChrome.COLOR_EMERALD,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_BATTERY_OPTIMIZE,
                                    "Оптимизация батареи и охлаждение",
                                    "Включите «Чистый режим» для отключения лишних эффектов меню и проверьте режим фоновой работы — Colgram засыпает при выключенном экране.",
                                    "В режиме энергосбережения Android анимации автоматически останавливаются.",
                                    "guide_battery_mode", 0, "Эффекты меню",
                                    "Отключите лишние эффекты для макс. автономности",
                                    "Все анимации сами засыпают в фоне и в Энергосбережении — 0% лишнего разряда!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_TRAFFIC_SAVER,
                                    "Экономия трафика (без лишних загрузок)",
                                    "Умный фильтр режет фоновую предзагрузку историй, тяжёлых GIF и авто-видео, оставляя открытые фото и ленту Новостей мгновенными.",
                                    "Счётчик в «Обход и сеть» показывает реально сэкономленные мегабайты.",
                                    "guide_traffic_saver", 0, "Экономия трафика",
                                    "Включите режим экономии трафика",
                                    "Экономия трафика режет лишние авто-видео в фоне, экономя до 70% мобильных МБ."
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_INFINITE_STORAGE,
                                    "Бесконечное хранилище и лимит кэша",
                                    "Задайте жёсткий потолок локального кэша (128 МБ – 1 ГБ) и используйте безлимитное облако Telegram: телефон остаётся пустым, а файлы возвращаются по тапу.",
                                    "Временные .tmp файлы и дубликаты очищаются автоматически.",
                                    "guide_infinite_storage", 0, "Бесконечное хранилище",
                                    "Настройте лимит кэша и облачное хранилище",
                                    "Ограничьте кэш телефона — медиа хранятся в облаке и открываются по тапу!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_SETTINGS_BACKUP,
                                    "Бэкап и перенос настроек",
                                    "Сохраните все настройки Colgram, палитру дизайна, фильтры и зашифрованный сейф аккаунтов в один файл для переноса за 10 секунд.",
                                    "Для сейфа аккаунтов используется локальное шифрование паролем.",
                                    "guide_settings_backup", 0, "Резервная копия",
                                    "Создайте или восстановите бэкап настроек",
                                    "Сохраните все настройки и сейф в один зашифрованный файл — перенос за 10 сек!"
                            )
                    )
            ),

            // 10. Бесплатный Telegram Premium в Colgram
            new GuideSpec(
                    GUIDE_PREMIUM,
                    "Премиум Colgram (бесплатно)",
                    "Премиум-стикеры и эмодзи, мгновенный перевод, расшифровка ГС, 0 рекламы и ускорение загрузок",
                    R.drawable.msg_premium_liststar,
                    ColgramMenuChrome.COLOR_VIOLET,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PREMIUM_OVERVIEW,
                                    "Все локальные функции Premium в одном хабе",
                                    "В разделе «Colgram Premium» собраны все разблокированные возможности без подписки и без риска блокировки аккаунта.",
                                    "Нажмите на любой пункт в хабе, чтобы включить или настроить функцию за секунду.",
                                    "guide_premium_hub", 0, "Premium",
                                    "Включайте нужные функции Premium в 1 тап",
                                    "Здесь собраны все бесплатные функции Premium — включайте их безопасно и сразу!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PREMIUM_EMOJIS,
                                    "Премиум-стикеры и эмодзи в Фейк-чате",
                                    "Отправляйте бесплатные премиум-стикеры в любых чатах и используйте все анимированные эмодзи и кастомные реакции внутри Фейк-чата.",
                                    "Замки на премиум-паках и категориях в Фейк-чате полностью сняты.",
                                    "guide_premium_stickers", 0, "Премиум-стикеры",
                                    "Выберите любой премиум-пак без замков",
                                    "Замки на стикерах и премиум-эмодзи сняты — пользуйтесь всеми паками свободно!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PREMIUM_TRANSLATE,
                                    "Мгновенный перевод чата и расшифровка ГС",
                                    "Верхняя кнопка перевода всего чата появляется сразу с первого открытия, а 3-уровневый локальный STT переводит голосовые сообщения в текст.",
                                    "Перевод работает и в чатах, и в ленте «Новости» автоматически.",
                                    "guide_premium_translate", 0, "Перевод",
                                    "Нажмите кнопку перевода вверху иностранного чата",
                                    "Перевод всего чата и расшифровка голосовых в текст работают в 1 касание!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PREMIUM_ADBLOCK_SPEED,
                                    "Ускорение загрузок, 0 рекламы и Скрытые истории",
                                    "Включите турбо-загрузку файлов, уберите навязчивые баннеры покупки Premium и просматривайте истории в режиме Невидимки.",
                                    "Все баннеры апселла Telegram Premium скрываются автоматически.",
                                    "guide_premium_speed", 0, "Ускорение",
                                    "Активируйте буст загрузок и скрытие рекламы",
                                    "Ускорение файлов, 0 рекламы и скрытый просмотр историй — всё уже под рукой!"
                            )
                    )
            ),

            // 11. Версии и 4-поточные OTA-обновления Colgram
            new GuideSpec(
                    GUIDE_UPDATES,
                    "Версии и обновления Colgram",
                    "Быстрая 4-поточная загрузка APK, проверка SHA-256, выбор Основной или Koliti AI сборки",
                    R.drawable.msg_download,
                    ColgramMenuChrome.COLOR_EMERALD,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_UPDATES_VERSIONS,
                                    "Прямая установка релизов с проверкой SHA-256",
                                    "Выберите любой опубликованный релиз Colgram из списка — приложение само скачает APK, проверит контрольную сумму SHA-256 и откроет установщик.",
                                    "Все аккаунты, чаты и настройки сохраняются при обновлении поверх.",
                                    "guide_updates_list", 0, "Сборки Colgram",
                                    "Нажмите на нужную версию Colgram в списке",
                                    "Выбирайте любую сборку — я проверю SHA-256 и обновлю поверх без потери данных!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_UPDATES_FLAVORS,
                                    "Основная сборка vs Koliti AI Edition",
                                    "Colgram автоматически подбирает APK под вашу редакцию: лёгкая «Основная» без весов ИИ или «Koliti AI» со встроенным ассистентом.",
                                    "Текущая редакция всегда указана в первой строке экрана версий.",
                                    "guide_updates_flavor", 0, "Colgram Client",
                                    "Проверьте вашу редакцию (Основная или Koliti AI)",
                                    "Основная — максимально лёгкая, а Koliti AI включает встроенного помощника!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_UPDATES_PARALLEL,
                                    "Сверхбыстрая загрузка в 4 параллельных потока",
                                    "Загрузчик тянет APK сразу в 4 потока с отображением МБ, скорости и оставшегося времени. Шторку можно свернуть и снова открыть из верхней карточки.",
                                    "При обрыве связи кнопка «Повторить» докачает файл без сброса.",
                                    "guide_updates_download", 0, "Загрузка",
                                    "Следите за скоростью в 4 потока в окне прогресса",
                                    "4 параллельных потока качают APK в разы быстрее и умеют докачивать после обрыва!"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_UPDATES_AUTO,
                                    "Автопроверка и слежение за базой Telegram",
                                    "Включите «Автопроверка обновлений» — Colgram уведомит о свежем релизе, а кнопка ↻ в правом верхнем углу проверит обновления и базу DrKLO/Telegram прямо сейчас.",
                                    "При желании можно указать свой fork-репозиторий в пункте «Репозиторий обновлений».",
                                    "guide_updates_auto", 0, "Автопроверка обновлений",
                                    "Включите автопроверку или нажмите ↻ в шапке",
                                    "Включите автопроверку или жмите ↻ в шапке — вы всегда будете на свежей версии!"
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
        String key = guideId.trim().toLowerCase(java.util.Locale.ROOT);
        for (int i = 0; i < ALL_GUIDES.size(); i++) {
            GuideSpec g = ALL_GUIDES.get(i);
            if (g.id.equals(key)) return g;
        }
        return ALL_GUIDES.get(0);
    }

    public static List<ColgramSpotlightOverlay.Step> buildSpotlightSteps(String guideId) {
        GuideSpec spec = findGuide(guideId);
        List<ColgramSpotlightOverlay.Step> out = new ArrayList<>(spec.steps.size());
        for (int i = 0; i < spec.steps.size(); i++) {
            StepSpec s = spec.steps.get(i);
            out.add(new ColgramSpotlightOverlay.Step(
                    s.spotlightTag,
                    s.spotlightActionBarId,
                    -1,
                    s.spotlightTextHint,
                    s.title,
                    s.body,
                    s.spotlightCardHint,
                    true
            ));
        }
        return out;
    }

    public static boolean hasSeenGuide(Context context, String guideId) {
        if (context == null || TextUtils.isEmpty(guideId)) return false;
        try {
            SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            return sp.getBoolean("seen_" + guideId.trim(), false);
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
    // Flagship Interactive Guide Player Sheet
    // -------------------------------------------------------------------------

    private static BottomSheet openGuidePlayerSheet(
            final Activity act,
            final BaseFragment fragment,
            final Theme.ResourcesProvider rp,
            final GuideSpec guide,
            int initialStep
    ) {
        dismissActiveSheet();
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

        TextView headerSub = new TextView(act);
        headerSub.setText("Колити-учитель показывает шаг за шагом · тап — пауза");
        headerSub.setTextColor(pal.textSecondary);
        headerSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        headerSub.setMaxLines(1);
        headerSub.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(headerSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

        final TextView stepBadgePill = ColgramUiKit.makePillChip(
                act,
                "Шаг 1/" + totalSteps,
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x28 : 0x16),
                readableAccent,
                0
        );
        headerRow.addView(stepBadgePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL, 6, 0, 8, 0));

        android.widget.ImageView closeBtn = ColgramMenuChrome.makeSheetCloseButton(act, pal, sheet::dismiss);
        headerRow.addView(closeBtn, LayoutHelper.createLinear(32, 32));

        // Animated 60fps Canvas Stage container (Telegram Premium feature-preview card)
        FrameLayout stageWrap = new FrameLayout(act);
        stageWrap.setPadding(dp(2), dp(2), dp(2), dp(2));
        stageWrap.setBackground(ColgramUiKit.makeRoundedBg(
                pal.chipSurface, 18f,
                ColgramUiKit.withAlpha(pal.textPrimary, pal.dark ? 0x14 : 0x0C), 0.75f));
        final ColgramGuideStageView stageView = new ColgramGuideStageView(act, rp);
        stageWrap.addView(stageView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 208));
        root.addView(stageWrap, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Step indicator pills + Prev / Play-Pause / Next control row (compact so narrow 320dp screens never clip)
        LinearLayout controlsRow = new LinearLayout(act);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(controlsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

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

        final android.widget.ImageView playPauseBtn = new android.widget.ImageView(act);
        playPauseBtn.setImageResource(R.drawable.msg_round_pause_m);
        playPauseBtn.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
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

        // Step instruction card with Professor Koliti speaker header
        LinearLayout infoCard = ColgramUiKit.makeCard(act, pal, false);
        TextView speakerPill = ColgramUiKit.makePillChip(
                act,
                "Колити-учитель объясняет",
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x26 : 0x14),
                readableAccent,
                0
        );
        infoCard.addView(speakerPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        final TextView stepTitleView = new TextView(act);
        stepTitleView.setTextColor(pal.textPrimary);
        stepTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        stepTitleView.setTypeface(AndroidUtilities.bold());
        infoCard.addView(stepTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        final TextView stepBodyView = new TextView(act);
        stepBodyView.setTextColor(pal.textSecondary);
        stepBodyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        stepBodyView.setLineSpacing(dp(2.5f), 1.0f);
        infoCard.addView(stepBodyView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final TextView stepTipView = new TextView(act);
        stepTipView.setTextColor(readableAccent);
        stepTipView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        stepTipView.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
        stepTipView.setPadding(dp(10), dp(7), dp(10), dp(7));
        stepTipView.setBackground(ColgramUiKit.makeRoundedBg(
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x1E : 0x12),
                10f,
                0,
                0f
        ));
        infoCard.addView(stepTipView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        root.addView(infoCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        // Auto-advance timer (every 3.5s while playing & attached)
        final Runnable[] autoTickRef = new Runnable[1];
        final Runnable scheduleAutoAdvance = () -> {
            if (autoTickRef[0] != null) {
                UI_HANDLER.removeCallbacks(autoTickRef[0]);
            }
            if (!cleaned.get() && autoPlaying[0]) {
                UI_HANDLER.postDelayed(autoTickRef[0], AUTO_ADVANCE_MS);
            }
        };

        final Runnable applyStepTextAndControls = () -> {
            StepSpec st = guide.steps.get(curIndex[0]);
            stepBadgePill.setText("Шаг " + (curIndex[0] + 1) + "/" + totalSteps);
            stepTitleView.setText((curIndex[0] + 1) + ". " + st.title);
            stepBodyView.setText(st.body);
            if (!TextUtils.isEmpty(st.tip)) {
                String cleanTip = st.tip.startsWith("Совет:") ? st.tip.substring("Совет:".length()).trim() : st.tip;
                stepTipView.setText("Совет Колити: " + cleanTip);
                stepTipView.setVisibility(View.VISIBLE);
            } else {
                stepTipView.setVisibility(View.GONE);
            }
            stageView.setSpeechText(st.kolitiSpeech);
            stageView.setPaused(!autoPlaying[0]);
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

        final boolean[] firstRenderDone = {false};
        final Runnable renderStep = () -> {
            final StepSpec st = guide.steps.get(curIndex[0]);
            if (!firstRenderDone[0]) {
                firstRenderDone[0] = true;
                applyStepTextAndControls.run();
                stageView.setSpeechText(st.kolitiSpeech);
                stageView.setScene(st.sceneId);
                return;
            }
            ColgramMenuChrome.Motion.animateStepCrossfade(infoCard, applyStepTextAndControls);
            ColgramMenuChrome.Motion.animateStepCrossfade(stageView, () -> {
                stageView.setSpeechText(st.kolitiSpeech);
                stageView.setScene(st.sceneId);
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
                curIndex[0] = targetIdx;
                renderStep.run();
                scheduleAutoAdvance.run();
            });
        }

        prevBtn.setOnClickListener(v -> {
            if (curIndex[0] > 0) {
                curIndex[0]--;
                renderStep.run();
                scheduleAutoAdvance.run();
            }
        });
        nextBtn.setOnClickListener(v -> {
            curIndex[0] = (curIndex[0] + 1) % totalSteps;
            renderStep.run();
            scheduleAutoAdvance.run();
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

        // Primary CTA ("Пошаговый показ на экране") + Secondary CTA ("Все гайды")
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
            UI_HANDLER.postDelayed(() -> openGuidesHubSheet(act, fragment, rp), 160L);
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
    // Guide Index Hub Sheet (All 6 Guides)
    // -------------------------------------------------------------------------

    private static BottomSheet openGuidesHubSheet(
            final Activity act,
            final BaseFragment fragment,
            final Theme.ResourcesProvider rp
    ) {
        dismissActiveSheet();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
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
        String hubBadge = seenTotal > 0
                ? (seenTotal + "/" + ALL_GUIDES.size() + " пройдено")
                : (ALL_GUIDES.size() + " гайдов");
        root.addView(ColgramUiKit.makeSheetHeader(
                act, pal, R.drawable.msg_info, ColgramMenuChrome.COLOR_BLUE,
                "Интерактивные гайды Colgram",
                "Колити-учитель в шапке с указкой объяснит каждую функцию шаг за шагом",
                hubBadge,
                sheet::dismiss
        ), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        int screenH = AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.y > 0
                ? AndroidUtilities.displaySize.y : dp(720);
        final int maxH = Math.max(dp(220), Math.min(dp(500), (int) (screenH * 0.58f)));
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

        LinearLayout listCol = new LinearLayout(act);
        listCol.setOrientation(LinearLayout.VERTICAL);
        listCol.setBackground(ColgramUiKit.makeRoundedBg(
                pal.cardSurface, ColgramUiKit.CARD_RADIUS_DP,
                ColgramUiKit.withAlpha(pal.textPrimary, pal.dark ? 0x14 : 0x0C), 0.75f));
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            listCol.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(ColgramUiKit.CARD_RADIUS_DP));
                }
            });
            listCol.setClipToOutline(true);
        }
        scroll.addView(listCol, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        int hubSelector = Theme.getColor(Theme.key_listSelector, rp);
        int hubDivider = Theme.getColor(Theme.key_divider, rp);
        if (hubDivider == 0) hubDivider = pal.borderSubtle;
        int hubChevronColor = Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon, rp);
        if (hubChevronColor == 0) hubChevronColor = pal.textSecondary;

        for (int i = 0; i < ALL_GUIDES.size(); i++) {
            final GuideSpec g = ALL_GUIDES.get(i);
            boolean seen = hasSeenGuide(act, g.id);

            LinearLayout card = new LinearLayout(act);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(14), dp(12), dp(14), dp(12));
            card.setBackground(Theme.createSelectorDrawable(hubSelector, Theme.RIPPLE_MASK_ALL));

            FrameLayout iconBadge = ColgramUiKit.makeIconBadge(
                    act, g.iconRes, g.accentColor,
                    ColgramUiKit.withAlpha(g.accentColor, pal.dark ? 0x26 : 0x16),
                    0
            );
            card.addView(iconBadge, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

            LinearLayout texts = new LinearLayout(act);
            texts.setOrientation(LinearLayout.VERTICAL);
            card.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView titleTv = new TextView(act);
            titleTv.setText(g.title);
            titleTv.setTextColor(pal.textPrimary);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            titleTv.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
            texts.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView subTv = new TextView(act);
            subTv.setText(g.shortSummary);
            subTv.setTextColor(pal.textSecondary);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            subTv.setMaxLines(2);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            subTv.setLineSpacing(dp(1.5f), 1.0f);
            texts.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            int pillColor = seen ? pal.semanticEmerald : g.accentColor;
            int pillTextColor = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                    pillColor,
                    pal.cardSurface,
                    ColgramMenuChrome.resolveThemeAccentFallback(true),
                    ColgramMenuChrome.resolveThemeAccentFallback(false),
                    4.5);
            TextView pill = ColgramUiKit.makePillChip(
                    act,
                    seen ? "Пройден" : formatStepCountRu(g.steps.size()),
                    ColgramUiKit.withAlpha(pillColor, pal.dark ? 0x26 : 0x16),
                    pillTextColor,
                    0
            );
            card.addView(pill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 8, 0, 6, 0));

            android.widget.ImageView chevronIv = new android.widget.ImageView(act);
            chevronIv.setImageResource(R.drawable.msg_arrowright);
            chevronIv.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
            chevronIv.setColorFilter(hubChevronColor, android.graphics.PorterDuff.Mode.SRC_IN);
            chevronIv.setAlpha(0.55f);
            card.addView(chevronIv, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL));

            card.setOnClickListener(v -> {
                sheet.dismiss();
                UI_HANDLER.postDelayed(() -> openGuidePlayerSheet(act, fragment, rp, g, 0), 150L);
            });
            listCol.addView(card, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            if (i < ALL_GUIDES.size() - 1) {
                View sep = new View(act);
                sep.setBackgroundColor(hubDivider);
                listCol.addView(sep, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 60, 0, 0, 0));
            }
        }

        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        TextView closeBtn = ColgramUiKit.makeCtaButton(
                act, pal, "Закрыть",
                pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
        closeBtn.setOnClickListener(v -> sheet.dismiss());
        root.addView(closeBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final Runnable cleanup = () -> {
            if (!cleaned.compareAndSet(false, true)) return;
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

    // -------------------------------------------------------------------------
    // Live On-Screen Spotlight Launcher (Same Screen or Auto-Navigate Target)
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
                if (!target.isFinishing() && target.getParentActivity() != null) {
                    ColgramSpotlightOverlay.startForGuide(target, guideId);
                }
            }, 190L);
            return;
        }

        // Launched from Guides Hub on another screen: open the matching Colgram screen and start spotlight there!
        BaseFragment nextScreen = createTargetFragmentForGuide(guideId);
        if (nextScreen != null && host.getParentLayout() != null) {
            try {
                if (GUIDE_VPN.equals(guideId)) {
                    ColgramProxyManager.populateSharedConfigProxies();
                }
                if (host.presentFragment(nextScreen)) {
                    final BaseFragment presented = nextScreen;
                    UI_HANDLER.postDelayed(() -> {
                        if (!presented.isFinishing() && presented.getParentActivity() != null) {
                            ColgramSpotlightOverlay.startForGuide(presented, guideId);
                        }
                    }, 430L);
                    return;
                }
            } catch (Throwable ignored) {}
        }

        final BaseFragment fallback = host;
        UI_HANDLER.postDelayed(() -> {
            if (!fallback.isFinishing() && fallback.getParentActivity() != null) {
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
                return "ColgramSettingsActivity".equals(cls) || "DialogsActivity".equals(cls) || "ChatActivity".equals(cls);
            case GUIDE_LOCAL_PROFILE:
                return "ColgramLocalProfileActivity".equals(cls);
            case GUIDE_PLUGINS:
                return "ColgramPluginsActivity".equals(cls);
            case GUIDE_NEWS:
                return "ColgramNewsFeedActivity".equals(cls);
            case GUIDE_CHATS_FILTERS:
            case GUIDE_BATTERY_BACKUP:
                return "ColgramSettingsActivity".equals(cls);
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

    private static void presentSheetSafely(Activity act, BaseFragment fragment, BottomSheet sheet, Runnable cleanup) {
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

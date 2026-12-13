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
            this.sceneId = sceneId;
            this.title = title;
            this.body = body;
            this.tip = tip;
            this.spotlightTag = spotlightTag;
            this.spotlightActionBarId = spotlightActionBarId;
            this.spotlightTextHint = spotlightTextHint;
            this.spotlightCardHint = spotlightCardHint;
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
                                    "Совет: фильтры ниже исключат ботов, архив и каналы только для чтения.",
                                    "guide_colemailer_include", 0, "Включить / исключить чаты",
                                    "Нажмите на выбор чатов или «Далее»"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_TEMPLATE,
                                    "Задайте текст и интервал",
                                    "Напишите шаблон с переменными {first_name}, {name}, {time}, приложите медиа и настройте джиттер-паузу (напр. 2–6 сек) против FloodWait.",
                                    "Совет: используйте «Пробный прогон (Dry-Run)» перед первым запуском.",
                                    "guide_colemailer_template", 0, "Текст шаблона",
                                    "Нажмите для редактирования текста"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_BANG,
                                    "Команда !инструкция в Избранном",
                                    "Включите команды и отправьте !инструкция себе в «Избранное» — управляйте папками, текстом и стартом прямо из чата.",
                                    "Безопасно: команды срабатывают строго в вашем «Избранном».",
                                    "guide_colemailer_commands", 0, "Управление командами",
                                    "Включите команды или нажмите «Далее»"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_COLEMAILER_RUN,
                                    "Запустите и контролируйте ход",
                                    "Нажмите кнопку отправки в шапке или «Запустить рассылку сейчас». Прогресс, пауза, стоп и журнал доставки обновляются в реальном времени.",
                                    "Можно поставить на паузу или остановить очередь в любой момент.",
                                    "guide_colemailer_start", 1, "Запустить рассылку",
                                    "Нажмите на иконку запуска в шапке"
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
                                    "Нажмите на карточку локального слоя, чтобы перепроверить порт.",
                                    "guide_vpn_local", 0, "Локальный слой",
                                    "Локальный обход активен автоматически"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_SYSTEM,
                                    "VPN для всех приложений",
                                    "Переключатель «Обход для всех приложений» поднимает системный VPN-туннель Android для браузера, YouTube и любых других программ.",
                                    "Включайте, когда нужен доступ за пределами Telegram.",
                                    "guide_vpn_system", 0, "Обход для всех приложений",
                                    "Нажмите, чтобы включить системный обход"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_SUBS,
                                    "Подписки (VLESS/Hysteria) и WARP",
                                    "Импортируйте ссылку подписки или ключ для выбора страны и быстрого переключения узлов — либо включите встроенный Cloudflare WARP в 1 тап.",
                                    "Обычный прокси автоматически отключается при активации WARP.",
                                    "guide_vpn_sub_import", 0, "Импорт VPN-подписки",
                                    "Нажмите для импорта подписки или ключа"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_VPN_ROUTING,
                                    "Отдельные маршруты и телеметрия",
                                    "Настройте отдельные маршруты для звонков и встроенного браузера и следите за пингом и активным профилем в карточке телеметрии.",
                                    "Если маршрут звонков недоступен, трафик не утечёт мимо.",
                                    "guide_vpn_calls", 0, "Звонки",
                                    "Выберите маршрут для звонков или «Готово»"
                            )
                    )
            ),

            // 3. Фейк-чат (Песочница)
            new GuideSpec(
                    GUIDE_FAKECHAT,
                    "Фейк-чат (Песочница)",
                    "Создание и перенос диалога, свайп-ответ, смена отправителя долгим нажатием и режим без палева",
                    R.drawable.msg_secret,
                    ColgramMenuChrome.COLOR_CRIMSON,
                    Arrays.asList(
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_CREATE,
                                    "Создайте или перенесите чат",
                                    "Создайте новый локальный диалог с нуля или скопируйте историю из реального чата. Всё хранится строго на устройстве — 0 байт уходит в сеть.",
                                    "Реальный собеседник никогда не узнает о песочнице.",
                                    "guide_fakechat_create", 0, "Создать",
                                    "Нажмите, чтобы создать фейк-чат"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_SWIPE,
                                    "Свайп-ответ и цитаты 1:1",
                                    "Свайпните любое сообщение влево, как в настоящем Telegram — появится кольцо ответа и баннер цитаты, а тап по ответу плавно перенесёт к оригиналу.",
                                    "Поддерживаются групповые чаты, фото, кружки и редактирование времени.",
                                    "guide_fakechat_list", 0, "Фейк-чат",
                                    "Откройте любой чат и свайпните сообщение"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_HOLD_SEND,
                                    "Смена отправителя удержанием Отправить",
                                    "Зажмите кнопку отправки (➤) на полсекунды, чтобы переключить сторону: писать «От себя» или «От собеседника» без лишних панелей.",
                                    "Также можно зажать скрепку для локальной отправки медиа от нужной стороны.",
                                    "guide_fakechat_send", 0, "Отправить",
                                    "Удерживайте кнопку Отправить внутри чата"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_FAKECHAT_STEALTH,
                                    "Режим без палева",
                                    "Включите «Режим без палева» в меню чата (⋮), чтобы скрыть метку песочницы — интерфейс станет неотличим от обычного диалога Telegram.",
                                    "Выйти из режима можно в любой момент через меню чата (⋮).",
                                    "guide_fakechat_stealth", 0, "без палева",
                                    "Переключается в меню (⋮) внутри фейк-чата"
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
                                    "Включите режим призрака здесь или в QuickBar"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_ANTIDELETE,
                                    "Анти-удаление по чатам и каналам",
                                    "Перехватывает удалённые сообщения и посты, отмечая их аккуратным бейджем. Можно настроить исключения отдельно для ЛС, групп и каналов.",
                                    "Удалённые сообщения хранятся только в вашей локальной базе.",
                                    "guide_privacy_antidelete", 0, "Анти-удаление",
                                    "Настройте сохранение удалённых сообщений"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_EDIT_HISTORY,
                                    "История изменений текста и медиа",
                                    "Если собеседник отредактировал текст или подменил фото/видео, нажмите на сообщение → «История изменений», чтобы увидеть все предыдущие версии.",
                                    "Изменённые фрагменты подсвечиваются наглядным diff-сравнением.",
                                    "guide_privacy_history", 0, "История",
                                    "Хранит все версии правок и замен медиа"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PRIVACY_MENTIONS,
                                    "Защита упоминаний и Анти-реакции",
                                    "Скрывайте навязчивые реакции и бейджи @упоминаний глобально, для целой папки (долгий тап по вкладке) или в конкретном чате через (⋮).",
                                    "Помогает полностью убрать лишний шум в больших группах.",
                                    "guide_privacy_reactions", 0, "реакц",
                                    "Переключайте глобально или в меню чата (⋮)"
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
                                    "Включите главный тумблер оформления"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_GIFTS,
                                    "Добавьте подарки и NFT в шапку",
                                    "Добавляйте реальные подарки из «Каталога Telegram» в 1 тап, собирайте NFT в конструкторе или превращайте любой анимированный стикер в подарок.",
                                    "Закрепите до 12 подарков — они будут плавать вокруг аватара.",
                                    "guide_profile_catalog", 0, "Каталог подарков Telegram",
                                    "Откройте каталог или конструктор NFT"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_BADGES,
                                    "Настройте значки и статус",
                                    "Включите локальную звезду Telegram Premium, официальную или кастомную галочку верификации, эмодзи-статус и рейтинг звёзд.",
                                    "Можно надеть локальный NFT-подарок прямо как эмодзи-статус.",
                                    "guide_profile_badges", 0, "Локальная звезда",
                                    "Включите звезду Premium или галочку ниже"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PROFILE_THEME,
                                    "Оформите шапку и сделайте бэкап",
                                    "Выберите одну из 24 палитр Telegram или свой HEX-градиент для шапки профиля и сохраните конфиг в JSON одной кнопкой.",
                                    "Нажмите «Открыть мой профиль», чтобы оценить результат 1:1.",
                                    "guide_profile_color", 0, "Цвет фона шапки",
                                    "Выберите цвет шапки или откройте профиль"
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
                                    "Включите встроенные инструменты в 1 тап"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_CATALOG,
                                    "Установка из каталога расширений",
                                    "Пролистайте вниз к «Каталогу расширений» и нажмите на любой плагин — Colgram скачает и активирует его автоматически.",
                                    "Даже без сети доступен встроенный офлайн-набор расширений.",
                                    "guide_plugins_catalog", 0, "Каталог расширений",
                                    "Прокрутите к каталогу и выберите плагин"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_INSTALL,
                                    "Свой .py код, ссылка или файл",
                                    "Нажмите «+» в шапке или пункты «Новый плагин», «По ссылке», «Из файла», чтобы загрузить любой .py / .plugin модуль.",
                                    "Поддерживается выбор файлов через безопасный системный SAF-пикер.",
                                    "guide_plugins_add", 104, "Установить по ссылке",
                                    "Нажмите «+» в шапке для добавления плагина"
                            ),
                            new StepSpec(
                                    ColgramGuideStageView.SCENE_PLUGINS_MANAGE,
                                    "Настройки и редактирование долгим тапом",
                                    "Зажмите установленный пользовательский плагин, чтобы открыть его UI-настройки, отредактировать Python-код или удалить файл.",
                                    "Кнопка обновления (↻) в шапке подгрузит свежие плагины из каталога.",
                                    "guide_plugins_refresh", 103, "Новый плагин",
                                    "Долгий тап по плагину открывает меню"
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
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x2A : 0x16),
                ColgramUiKit.withAlpha(guide.accentColor, 0x4C)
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
        headerSub.setText("Анимированный гайд · тапните сцену для паузы");
        headerSub.setTextColor(pal.textSecondary);
        headerSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        headerSub.setMaxLines(1);
        headerSub.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(headerSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

        final TextView stepBadgePill = ColgramUiKit.makePillChip(
                act,
                "Шаг 1/" + totalSteps,
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x2C : 0x16),
                guide.accentColor,
                ColgramUiKit.withAlpha(guide.accentColor, 0x50)
        );
        headerRow.addView(stepBadgePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL, 6, 0, 8, 0));

        TextView closeBtn = new TextView(act);
        closeBtn.setText("✕");
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setTextColor(pal.textSecondary);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        ColgramMenuChrome.attachTactileFeedback(closeBtn, 99, pal.chipSurface, pal.borderSubtle,
                pal.dark ? 0x28FFFFFF : 0x180F172A);
        closeBtn.setOnClickListener(v -> sheet.dismiss());
        headerRow.addView(closeBtn, LayoutHelper.createLinear(32, 32));

        // Animated 60fps Canvas Stage container
        FrameLayout stageWrap = new FrameLayout(act);
        stageWrap.setPadding(dp(2), dp(2), dp(2), dp(2));
        stageWrap.setBackground(ColgramUiKit.makeRoundedBg(
                pal.cardSurface, 18f,
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x4C : 0x30), 1f));
        final ColgramGuideStageView stageView = new ColgramGuideStageView(act, rp);
        stageWrap.addView(stageView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 192));
        root.addView(stageWrap, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Step indicator pills + Prev / Play-Pause / Next control row
        LinearLayout controlsRow = new LinearLayout(act);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(controlsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        final TextView prevBtn = makeCompactControlBtn(act, pal, "‹ Назад", pal.chipSurface, pal.textPrimary, pal.borderSubtle);
        controlsRow.addView(prevBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));

        final LinearLayout pillsRow = new LinearLayout(act);
        pillsRow.setOrientation(LinearLayout.HORIZONTAL);
        pillsRow.setGravity(Gravity.CENTER);
        controlsRow.addView(pillsRow, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        final TextView[] stepPills = new TextView[totalSteps];
        for (int i = 0; i < totalSteps; i++) {
            final int pillIdx = i;
            TextView pill = new TextView(act);
            pill.setText(String.valueOf(i + 1));
            pill.setGravity(Gravity.CENTER);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
            pill.setTypeface(AndroidUtilities.bold());
            pill.setPadding(dp(9), dp(4), dp(9), dp(4));
            stepPills[i] = pill;
            pillsRow.addView(pill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    i == 0 ? 0 : 4, 0, 0, 0));
        }

        final TextView playPauseBtn = makeCompactControlBtn(
                act, pal, "⏸ Авто",
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x26 : 0x14),
                guide.accentColor,
                ColgramUiKit.withAlpha(guide.accentColor, 0x48));
        controlsRow.addView(playPauseBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 6, 0));

        final TextView nextBtn = makeCompactControlBtn(act, pal, "Далее ›", pal.chipSurface, pal.textPrimary, pal.borderSubtle);
        controlsRow.addView(nextBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        // Step instruction card
        LinearLayout infoCard = ColgramUiKit.makeCard(act, pal, false);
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
        stepTipView.setTextColor(guide.accentColor);
        stepTipView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        stepTipView.setTypeface(AndroidUtilities.bold());
        stepTipView.setPadding(dp(10), dp(6), dp(10), dp(6));
        stepTipView.setBackground(ColgramUiKit.makeRoundedBg(
                ColgramUiKit.withAlpha(guide.accentColor, pal.dark ? 0x1E : 0x10),
                10f,
                ColgramUiKit.withAlpha(guide.accentColor, 0x38),
                1f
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

        final Runnable renderStep = () -> {
            StepSpec st = guide.steps.get(curIndex[0]);
            stepBadgePill.setText("Шаг " + (curIndex[0] + 1) + "/" + totalSteps);
            stepTitleView.setText((curIndex[0] + 1) + ". " + st.title);
            stepBodyView.setText(st.body);
            if (!TextUtils.isEmpty(st.tip)) {
                stepTipView.setText(st.tip);
                stepTipView.setVisibility(View.VISIBLE);
            } else {
                stepTipView.setVisibility(View.GONE);
            }
            stageView.setScene(st.sceneId);
            stageView.setPaused(!autoPlaying[0]);
            playPauseBtn.setText(autoPlaying[0] ? "⏸ Авто" : "▶ Старт");

            for (int i = 0; i < totalSteps; i++) {
                boolean active = i == curIndex[0];
                stepPills[i].setTextColor(active ? org.colgram.core.ColgramThemePolicy.contrastInkOn(guide.accentColor) : pal.textSecondary);
                stepPills[i].setBackground(ColgramUiKit.makeRoundedBg(
                        active ? guide.accentColor : pal.chipSurface,
                        999f,
                        active ? 0 : pal.borderSubtle,
                        active ? 0f : 1f
                ));
            }
            prevBtn.setAlpha(curIndex[0] > 0 ? 1f : 0.45f);
            nextBtn.setText(curIndex[0] + 1 < totalSteps ? "Далее ›" : "Повтор ↻");
            if (curIndex[0] == totalSteps - 1) {
                markGuideSeen(act, guide.id);
            }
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
            playPauseBtn.setText(autoPlaying[0] ? "⏸ Авто" : "▶ Старт");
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

        root.addView(ColgramUiKit.makeSheetHeader(
                act, pal, R.drawable.msg_info, pal.accentPrimary,
                "Интерактивные гайды Colgram",
                "Анимированный показ и пошаговые подсказки прямо на экране",
                ALL_GUIDES.size() + " гайдов"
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
        scroll.addView(listCol, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        for (int i = 0; i < ALL_GUIDES.size(); i++) {
            final GuideSpec g = ALL_GUIDES.get(i);
            boolean seen = hasSeenGuide(act, g.id);

            LinearLayout card = new LinearLayout(act);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(13), dp(11), dp(13), dp(11));
            ColgramMenuChrome.attachTactileFeedback(
                    card,
                    ColgramUiKit.INNER_CARD_RADIUS_DP,
                    pal.cardSurface,
                    seen ? ColgramUiKit.withAlpha(pal.semanticEmerald, 0x45) : pal.borderSubtle,
                    ColgramUiKit.withAlpha(g.accentColor, pal.dark ? 0x2A : 0x18)
            );

            FrameLayout iconBadge = ColgramUiKit.makeIconBadge(
                    act, g.iconRes, g.accentColor,
                    ColgramUiKit.withAlpha(g.accentColor, pal.dark ? 0x26 : 0x16),
                    ColgramUiKit.withAlpha(g.accentColor, 0x42)
            );
            card.addView(iconBadge, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

            LinearLayout texts = new LinearLayout(act);
            texts.setOrientation(LinearLayout.VERTICAL);
            card.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView titleTv = new TextView(act);
            titleTv.setText(g.title);
            titleTv.setTextColor(pal.textPrimary);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            titleTv.setTypeface(AndroidUtilities.bold());
            texts.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView subTv = new TextView(act);
            subTv.setText(g.shortSummary);
            subTv.setTextColor(pal.textSecondary);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            subTv.setMaxLines(2);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            subTv.setLineSpacing(dp(1.5f), 1.0f);
            texts.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            TextView pill = ColgramUiKit.makePillChip(
                    act,
                    seen ? "✓ Пройден" : (g.steps.size() + " шага"),
                    ColgramUiKit.withAlpha(seen ? pal.semanticEmerald : g.accentColor, pal.dark ? 0x28 : 0x15),
                    seen ? pal.semanticEmerald : g.accentColor,
                    ColgramUiKit.withAlpha(seen ? pal.semanticEmerald : g.accentColor, 0x44)
            );
            card.addView(pill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 8, 0, 0, 0));

            card.setOnClickListener(v -> {
                sheet.dismiss();
                UI_HANDLER.postDelayed(() -> openGuidePlayerSheet(act, fragment, rp, g, 0), 150L);
            });
            listCol.addView(card, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    0, 0, 0, i == ALL_GUIDES.size() - 1 ? 0 : 8));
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
            @Override public void onViewAttachedToWindow(@NonNull View v) {}
            @Override public void onViewDetachedFromWindow(@NonNull View v) { cleanup.run(); }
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
                return new ColgramSettingsActivity();
            case GUIDE_LOCAL_PROFILE:
                return new ColgramLocalProfileActivity();
            case GUIDE_PLUGINS:
                return new ColgramPluginsActivity();
            default:
                return null;
        }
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
        btn.setPadding(dp(11), dp(7), dp(11), dp(7));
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

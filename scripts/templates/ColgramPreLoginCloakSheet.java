package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.PorterDuff;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.colgram.core.ColgramCloak;
import org.colgram.core.ColgramConfig;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.Switch;

import java.util.ArrayList;
import java.util.List;

/**
 * ColgramPreLoginCloakSheet — Instant pre-login & live MTProto Device Cloak inspector/selector.
 *
 * Allows inspecting the exact armed MTProto initConnection wire fields (device_model,
 * system_version, app_version, lang_code), toggling Device Cloak ON/OFF, or switching presets
 * BEFORE auth.sendCode / signIn (and live on active accounts via native_setDeviceIdentity).
 *
 * Strictly zero Koliti imports so it compiles identically on --koliti and --no-koliti builds.
 */
public final class ColgramPreLoginCloakSheet {

    private ColgramPreLoginCloakSheet() {
    }

    private static boolean isRuLocale() {
        LocaleController.LocaleInfo info = LocaleController.getInstance().getCurrentLocaleInfo();
        return info != null && "ru".equalsIgnoreCase(info.shortName);
    }

    public static BottomSheet show(BaseFragment fragment) {
        return show(fragment, null);
    }

    public static BottomSheet show(BaseFragment fragment, Runnable onChanged) {
        if (fragment == null) return null;
        Activity act = fragment.getParentActivity();
        return showInternal(fragment, act, fragment.getResourceProvider(), onChanged);
    }

    public static BottomSheet show(Activity activity, Theme.ResourcesProvider rp, Runnable onChanged) {
        return showInternal(null, activity, rp, onChanged);
    }

    private static BottomSheet showInternal(
            BaseFragment fragment,
            Activity act,
            Theme.ResourcesProvider rp,
            Runnable onChanged) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return null;
        Context appCtx = act.getApplicationContext() != null ? act.getApplicationContext() : act;
        try {
            ColgramConfig.init(appCtx);
        } catch (Throwable ignored) {}

        final boolean ru = isRuLocale();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();

        LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        root.addView(
                ColgramUiKit.makeSheetHeader(
                        act,
                        pal,
                        R.drawable.msg_secret,
                        pal.accentPrimary,
                        ru ? "Маскировка устройства" : "Device Identity Cloak",
                        ru ? "Проверка и смена отпечатка до входа" : "Verify & switch wire identity before login",
                        null
                ),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT)
        );

        // 1. Live armed MTProto wire identity preview card
        LinearLayout wireCard = ColgramUiKit.makeCard(act, pal, true);
        LinearLayout wireTopRow = new LinearLayout(act);
        wireTopRow.setOrientation(LinearLayout.HORIZONTAL);
        wireTopRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView wireHeader = new TextView(act);
        wireHeader.setText(ru ? "Активный отпечаток initConnection" : "Armed initConnection Wire Identity");
        wireHeader.setTextColor(pal.textPrimary);
        wireHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        wireHeader.setTypeface(AndroidUtilities.bold());
        wireTopRow.addView(wireHeader, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        final TextView statusPill = ColgramUiKit.makePillChip(
                act,
                "",
                ColgramUiKit.withAlpha(pal.semanticEmerald, pal.dark ? 0x28 : 0x16),
                pal.semanticEmerald,
                ColgramUiKit.withAlpha(pal.semanticEmerald, 0x48)
        );
        wireTopRow.addView(statusPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        wireCard.addView(wireTopRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final TextView valModel = addWireFieldRow(act, pal, wireCard, "device_model");
        final TextView valSys = addWireFieldRow(act, pal, wireCard, "system_version");
        final TextView valApp = addWireFieldRow(act, pal, wireCard, "app_version");
        final TextView valLang = addWireFieldRow(act, pal, wireCard, "lang_code");

        final TextView wireHint = new TextView(act);
        wireHint.setTextColor(pal.textSecondary);
        wireHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        wireHint.setLineSpacing(ColgramUiKit.dp(1.5f), 1.0f);
        wireCard.addView(wireHint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        final TextView[] ctaBtnRef = new TextView[1];
        final BottomSheet[] sheetRef = new BottomSheet[1];

        root.addView(wireCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // 2. Master Device Cloak switch card
        LinearLayout toggleCard = new LinearLayout(act);
        toggleCard.setOrientation(LinearLayout.HORIZONTAL);
        toggleCard.setGravity(Gravity.CENTER_VERTICAL);
        toggleCard.setPadding(ColgramUiKit.dp(14), ColgramUiKit.dp(11), ColgramUiKit.dp(14), ColgramUiKit.dp(11));
        ColgramMenuChrome.attachTactileFeedback(
                toggleCard,
                ColgramUiKit.INNER_CARD_RADIUS_DP,
                pal.cardSurface,
                pal.borderSubtle,
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x26 : 0x16)
        );

        LinearLayout toggleTexts = new LinearLayout(act);
        toggleTexts.setOrientation(LinearLayout.VERTICAL);
        TextView toggleTitle = new TextView(act);
        toggleTitle.setText(ru ? "Маскировка модели и ОС" : "Mask device model & SDK");
        toggleTitle.setTextColor(pal.textPrimary);
        toggleTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        toggleTitle.setTypeface(AndroidUtilities.bold());
        toggleTexts.addView(toggleTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView toggleSub = new TextView(act);
        toggleSub.setText(ru
                ? "Включено по умолчанию. Скрывает реальную модель телефона в MTProto и Mini Apps."
                : "Enabled by default. Hides real phone hardware in MTProto & Mini Apps.");
        toggleSub.setTextColor(pal.textSecondary);
        toggleSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        toggleSub.setLineSpacing(ColgramUiKit.dp(1.5f), 1.0f);
        toggleTexts.addView(toggleSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        toggleCard.addView(toggleTexts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 10, 0));

        final Switch cloakSwitch = new Switch(act, rp);
        cloakSwitch.setColors(Theme.key_switchTrack, Theme.key_switchTrackChecked, Theme.key_windowBackgroundWhite, Theme.key_windowBackgroundWhite);
        cloakSwitch.setClickable(false);
        cloakSwitch.setFocusable(false);
        toggleCard.addView(cloakSwitch, LayoutHelper.createLinear(37, 20, Gravity.CENTER_VERTICAL));

        root.addView(toggleCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // 3. Quick actions row: Random Profile + Custom Model
        LinearLayout quickRow = new LinearLayout(act);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView randomBtn = ColgramUiKit.makeCtaButton(
                act,
                ru ? "Случайный профиль" : "Random profile",
                pal.cardSurface,
                pal.accentPrimary,
                true,
                ColgramUiKit.withAlpha(pal.accentPrimary, 0x48)
        );
        TextView customBtn = ColgramUiKit.makeCtaButton(
                act,
                ru ? "Своя модель…" : "Custom model…",
                pal.cardSurface,
                pal.textPrimary,
                true,
                pal.borderSubtle
        );
        quickRow.addView(randomBtn, LayoutHelper.createLinear(0, 42, 1f, 0, 0, 8, 0));
        quickRow.addView(customBtn, LayoutHelper.createLinear(0, 42, 1f));
        root.addView(quickRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // 4. Scrollable hardware preset list derived directly from ColgramCloak.getPresetProfiles()
        final ColgramCloak.DeviceProfile[] presets = ColgramCloak.getPresetProfiles();
        LinearLayout presetsWrap = new LinearLayout(act);
        presetsWrap.setOrientation(LinearLayout.VERTICAL);
        final List<PresetCardRefs> cardRefs = new ArrayList<>(presets.length);

        ScrollView scroll = new ScrollView(act) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int screenH = AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.y > 0
                        ? AndroidUtilities.displaySize.y : ColgramUiKit.dp(720);
                int maxH = Math.max(ColgramUiKit.dp(150), (int) (screenH * 0.34f));
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int size = MeasureSpec.getSize(heightMeasureSpec);
                if (mode == MeasureSpec.UNSPECIFIED || size > maxH) {
                    heightMeasureSpec = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST);
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.addView(presetsWrap);

        final Runnable refreshUi = () -> {
            boolean cloakOn = ColgramConfig.isCloakEnabled();
            boolean restartPending = ConnectionsManager.colgramIsDeviceIdentityRestartPending();
            cloakSwitch.setChecked(cloakOn, true);

            int pillAccent = restartPending
                    ? pal.semanticAmber
                    : (cloakOn ? pal.semanticEmerald : pal.semanticAmber);
            String pillLabel;
            if (restartPending) {
                pillLabel = ru ? "Нужен перезапуск" : "Restart required";
            } else if (cloakOn) {
                pillLabel = ru ? "Активно в MTProto" : "Active in MTProto";
            } else {
                pillLabel = ru ? "Маскировка ВЫКЛ" : "Cloak OFF";
            }
            statusPill.setText(pillLabel);
            statusPill.setTextColor(pillAccent);
            statusPill.setBackground(ColgramUiKit.makeRoundedBg(
                    ColgramUiKit.withAlpha(pillAccent, pal.dark ? 0x28 : 0x16),
                    ColgramUiKit.PILL_RADIUS_DP,
                    ColgramUiKit.withAlpha(pillAccent, 0x4A),
                    1f
            ));

            String liveModel = ConnectionsManager.colgramGetLiveWireModel();
            String liveSys = ConnectionsManager.colgramGetLiveWireSystemVersion();
            valModel.setText(liveModel);
            valSys.setText(liveSys);
            valApp.setText(ConnectionsManager.colgramGetLiveWireAppVersion());
            valLang.setText(ConnectionsManager.colgramGetLiveWireLangCode());

            if (restartPending) {
                String cfgModel = ConnectionsManager.colgramGetConfiguredWireModel();
                String cfgSys = ConnectionsManager.colgramGetConfiguredWireSystemVersion();
                wireHint.setTextColor(pal.semanticAmber);
                wireHint.setText(ru
                        ? ("В текущей сессии: " + liveModel + " · После перезапуска: " + cfgModel + " (" + cfgSys + ")")
                        : ("Current session: " + liveModel + " · After restart: " + cfgModel + " (" + cfgSys + ")"));
            } else {
                wireHint.setTextColor(pal.textSecondary);
                wireHint.setText(ru
                        ? "Применено к текущей MTProto-сессии. Реальная локаль сохраняется."
                        : "Applied to active MTProto session. Real locale is preserved.");
            }

            if (ctaBtnRef[0] != null) {
                if (restartPending) {
                    ctaBtnRef[0].setText(ru ? "Перезапустить и применить" : "Restart & Apply");
                    ctaBtnRef[0].setOnClickListener(v -> {
                        if (sheetRef[0] != null) {
                            sheetRef[0].dismiss();
                        }
                        restartApplicationCleanly(act);
                    });
                } else {
                    ctaBtnRef[0].setText(ru ? "Готово" : LocaleController.getString(R.string.Done));
                    ctaBtnRef[0].setOnClickListener(v -> {
                        if (sheetRef[0] != null) {
                            sheetRef[0].dismiss();
                        }
                    });
                }
            }

            String effectiveModel = ColgramCloak.getEffectiveDeviceModel();
            for (PresetCardRefs ref : cardRefs) {
                boolean active = cloakOn && ref.profile.model.equalsIgnoreCase(effectiveModel);
                int fill = active
                        ? ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x24 : 0x12)
                        : pal.cardSurface;
                int stroke = active
                        ? ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x66 : 0x48)
                        : pal.borderSubtle;
                int ripple = ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2A : 0x18);
                ColgramMenuChrome.attachTactileFeedback(ref.card, ColgramUiKit.INNER_CARD_RADIUS_DP, fill, stroke, ripple);
                ref.badge.setVisibility(active ? View.VISIBLE : View.GONE);
            }
        };

        final Runnable applyAndNotify = () -> {
            ConnectionsManager.colgramReloadDeviceIdentity();
            refreshUi.run();
            if (onChanged != null) {
                onChanged.run();
            }
        };

        for (int i = 0; i < presets.length; i++) {
            final ColgramCloak.DeviceProfile profile = presets[i];
            LinearLayout card = new LinearLayout(act);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(ColgramUiKit.dp(12), ColgramUiKit.dp(10), ColgramUiKit.dp(12), ColgramUiKit.dp(10));

            FrameLayout iconBox = ColgramUiKit.makeIconBadge(
                    act,
                    R.drawable.msg_secret,
                    pal.accentPrimary,
                    ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x24 : 0x14),
                    ColgramUiKit.withAlpha(pal.accentPrimary, 0x38)
            );
            card.addView(iconBox, LayoutHelper.createLinear(
                    ColgramUiKit.ICON_BADGE_SIZE_DP,
                    ColgramUiKit.ICON_BADGE_SIZE_DP,
                    Gravity.CENTER_VERTICAL,
                    0, 0, 10, 0
            ));

            LinearLayout texts = new LinearLayout(act);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView tvTitle = new TextView(act);
            tvTitle.setText(profile.displayName);
            tvTitle.setTextColor(pal.textPrimary);
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            tvTitle.setTypeface(AndroidUtilities.bold());
            tvTitle.setSingleLine(true);
            tvTitle.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(tvTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView tvSub = new TextView(act);
            tvSub.setText(profile.model + " · " + profile.systemVersion);
            tvSub.setTextColor(pal.textSecondary);
            tvSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            tvSub.setSingleLine(true);
            tvSub.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(tvSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));
            card.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView activePill = ColgramUiKit.makePillChip(
                    act,
                    ru ? "Активно" : "Active",
                    ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2C : 0x18),
                    pal.accentPrimary,
                    ColgramUiKit.withAlpha(pal.accentPrimary, 0x4A)
            );
            card.addView(activePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 8, 0, 0, 0));

            card.setOnClickListener(v -> {
                ColgramConfig.setSpoofDeviceModel(profile.model);
                ColgramConfig.setSpoofSystemVersion(profile.systemVersion);
                if (!ColgramConfig.isCloakEnabled()) {
                    ColgramConfig.setCloakEnabled(true);
                }
                applyAndNotify.run();
            });

            cardRefs.add(new PresetCardRefs(profile, card, activePill));
            presetsWrap.addView(card, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    0, 0, 0, i == presets.length - 1 ? 0 : 7
            ));
        }

        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        toggleCard.setOnClickListener(v -> {
            boolean next = !ColgramConfig.isCloakEnabled();
            ColgramConfig.setCloakEnabled(next);
            applyAndNotify.run();
        });

        randomBtn.setOnClickListener(v -> {
            ColgramCloak.DeviceProfile rnd = ColgramCloak.getRandomProfile();
            ColgramConfig.setSpoofDeviceModel(rnd.model);
            ColgramConfig.setSpoofSystemVersion(rnd.systemVersion);
            if (!ColgramConfig.isCloakEnabled()) {
                ColgramConfig.setCloakEnabled(true);
            }
            applyAndNotify.run();
        });

        customBtn.setOnClickListener(v -> ColgramUiKit.showInputSheet(
                act,
                rp,
                R.drawable.msg_edit,
                ru ? "Своя модель устройства" : "Custom Device Model",
                ru ? "Формат Build.MANUFACTURER + Build.MODEL" : "Build.MANUFACTURER + Build.MODEL format",
                ru ? "Например: Google Pixel 9 Pro" : "Example: Google Pixel 9 Pro",
                ColgramCloak.getEffectiveDeviceModel(),
                InputType.TYPE_CLASS_TEXT,
                false,
                false,
                true,
                ru ? "Применить" : "Apply",
                raw -> {
                    String model = raw == null ? "" : raw.trim();
                    if (model.isEmpty()) return;
                    ColgramConfig.setSpoofDeviceModel(model);
                    if (!ColgramConfig.isCloakEnabled()) {
                        ColgramConfig.setCloakEnabled(true);
                    }
                    applyAndNotify.run();
                },
                null,
                null
        ));

        BottomSheet.Builder builder = new BottomSheet.Builder(act, false, rp);
        builder.setApplyTopPadding(false);
        builder.setApplyBottomPadding(false);
        builder.setCustomView(root);
        final BottomSheet sheet = builder.create();
        sheetRef[0] = sheet;
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        TextView doneBtn = ColgramUiKit.makeCtaButton(
                act,
                ru ? "Готово" : LocaleController.getString(R.string.Done),
                pal.accentPrimary,
                0xFFFFFFFF,
                false,
                0
        );
        ctaBtnRef[0] = doneBtn;
        doneBtn.setOnClickListener(v -> sheet.dismiss());
        root.addView(doneBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, ColgramUiKit.CTA_HEIGHT_DP));

        refreshUi.run();

        boolean shownViaFragment = false;
        if (fragment != null && !fragment.isFinishing() && fragment.getParentActivity() == act) {
            try {
                if (fragment.showDialog(sheet) != null) {
                    shownViaFragment = true;
                }
            } catch (Throwable ignored) {}
        }
        if (!shownViaFragment) {
            try {
                sheet.show();
            } catch (Throwable ignored) {}
        }
        return sheet;
    }

    private static TextView addWireFieldRow(
            Context ctx,
            ColgramAeroStyler.Palette pal,
            LinearLayout parent,
            String key) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView kView = new TextView(ctx);
        kView.setText(key);
        kView.setTextColor(pal.textSecondary);
        kView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        kView.setSingleLine(true);
        row.addView(kView, LayoutHelper.createLinear(112, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));

        TextView vView = new TextView(ctx);
        vView.setTextColor(pal.textPrimary);
        vView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        vView.setTypeface(AndroidUtilities.bold());
        vView.setSingleLine(true);
        vView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        vView.setTextIsSelectable(true);
        row.addView(vView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        parent.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 3));
        return vView;
    }

    private static void restartApplicationCleanly(Activity activity) {
        if (activity == null) {
            return;
        }
        try {
            Intent launchIntent = activity.getPackageManager().getLaunchIntentForPackage(activity.getPackageName());
            if (launchIntent != null && launchIntent.getComponent() != null) {
                Intent restart = Intent.makeRestartActivityTask(launchIntent.getComponent());
                restart.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                activity.startActivity(restart);
            }
        } catch (Throwable ignored) {}
        try {
            activity.finishAffinity();
        } catch (Throwable ignored) {}
        try {
            android.os.Process.killProcess(android.os.Process.myPid());
        } catch (Throwable ignored) {}
    }

    private static final class PresetCardRefs {
        final ColgramCloak.DeviceProfile profile;
        final LinearLayout card;
        final TextView badge;

        PresetCardRefs(ColgramCloak.DeviceProfile profile, LinearLayout card, TextView badge) {
            this.profile = profile;
            this.card = card;
            this.badge = badge;
        }
    }
}

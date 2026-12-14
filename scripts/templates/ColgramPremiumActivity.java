package org.telegram.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Outline;
import android.graphics.PorterDuff;
import android.os.Build;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramBuildFlags;
import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramDesignConfig;
import org.colgram.core.ColgramFreePremiumStickers;
import org.colgram.core.ColgramPremiumConfig;
import org.colgram.core.ColgramSavedTagsStore;
import org.colgram.core.ColgramShieldConfig;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.video.VideoAds;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.List;

/**
 * Colgram Premium+ Hub — real client-side Premium+ capabilities without fake server claims.
 * Zero AlertDialog.Builder; always applies icon/chrome BEFORE setText* to prevent any text overlap.
 */
public class ColgramPremiumActivity extends BaseFragment {

    private RecyclerListView listView;
    private ListAdapter listAdapter;
    private long lastNavTapMs;

    private int rowCount;
    private int heroRow;

    private int unlocksHeaderRow;
    private int freePremiumStickersRow;
    private int downloadSpeedBoostRow;
    private int hidePremiumUpsellsRow;
    private int localProfileCosmeticsRow;
    private int fakeChatPremiumEmojiRow;
    private int kolitiGuideTipRow;
    private int unlocksSectionRow;

    private int savedHeaderRow;
    private int savedTagsToggleRow;
    private int savedTagsExportRow;
    private int savedTagsImportRow;
    private int savedSectionRow;

    private int adsLimitsHeaderRow;
    private int blockAdsRow;
    private int bypassNoForwardsRow;
    private int adsLimitsSectionRow;

    private int voiceTranslateHeaderRow;
    private int localSttRow;
    private int localSttFirstRow;
    private int localTranslatorRow;
    private int voiceTranslateSectionRow;

    private int comfortHeaderRow;
    private int hideStoriesRow;
    private int autoHideArchiveRow;
    private int startFolderRow;
    private int doubleTapReactionRow;
    private int appIconsRow;
    private int comfortSectionRow;

    private int privacyStorageHeaderRow;
    private int infiniteStorageRow;
    private int ghostHubRow;
    private int antiSpamHubRow;
    private int defenderHubRow;
    private int footerInfoRow;

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        Context ctx = getParentActivity() != null ? getParentActivity() : org.telegram.messenger.ApplicationLoader.applicationContext;
        ColgramPremiumConfig.init(ctx);
        ColgramDesignConfig.init(ctx);
        ColgramFreePremiumStickers.isEnabled(ctx);
        ColgramSavedTagsStore.init(ctx);
        ColgramShieldConfig.init(ctx);
        updateRows();
        return true;
    }

    private void updateRows() {
        rowCount = 0;
        heroRow = rowCount++;

        unlocksHeaderRow = rowCount++;
        freePremiumStickersRow = rowCount++;
        downloadSpeedBoostRow = rowCount++;
        hidePremiumUpsellsRow = rowCount++;
        localProfileCosmeticsRow = rowCount++;
        fakeChatPremiumEmojiRow = rowCount++;
        kolitiGuideTipRow = rowCount++;
        unlocksSectionRow = rowCount++;

        savedHeaderRow = rowCount++;
        savedTagsToggleRow = rowCount++;
        savedTagsExportRow = rowCount++;
        savedTagsImportRow = rowCount++;
        savedSectionRow = rowCount++;

        adsLimitsHeaderRow = rowCount++;
        blockAdsRow = rowCount++;
        bypassNoForwardsRow = rowCount++;
        adsLimitsSectionRow = rowCount++;

        voiceTranslateHeaderRow = rowCount++;
        localSttRow = rowCount++;
        localSttFirstRow = rowCount++;
        localTranslatorRow = rowCount++;
        voiceTranslateSectionRow = rowCount++;

        comfortHeaderRow = rowCount++;
        hideStoriesRow = rowCount++;
        autoHideArchiveRow = rowCount++;
        startFolderRow = rowCount++;
        doubleTapReactionRow = rowCount++;
        appIconsRow = rowCount++;
        comfortSectionRow = rowCount++;

        privacyStorageHeaderRow = rowCount++;
        infiniteStorageRow = rowCount++;
        ghostHubRow = rowCount++;
        antiSpamHubRow = rowCount++;
        defenderHubRow = rowCount++;
        footerInfoRow = rowCount++;

        if (listAdapter != null) {
            listAdapter.notifyDataSetChanged();
        }
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Colgram Premium+");
        ColgramMenuChrome.styleActionBar(actionBar);
        actionBar.createMenu().addItem(901, R.drawable.msg_info).setContentDescription("Интерактивный гайд");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == 901) {
                    ColgramGuideSheet.show(ColgramPremiumActivity.this, "premium");
                }
            }
        });

        fragmentView = new FrameLayout(context);
        FrameLayout root = (FrameLayout) fragmentView;
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        ColgramMenuChrome.setupTelegramSectionsList(listView);
        root.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listAdapter = new ListAdapter(context);
        listView.setAdapter(listAdapter);

        listView.setOnItemClickListener((view, position) -> {
            if (isFinishing()) return;
            handleRowClick(view, position);
        });

        return fragmentView;
    }

    private boolean canNavigateNow() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastNavTapMs < 360L) {
            return false;
        }
        lastNavTapMs = now;
        return true;
    }

    private void handleRowClick(View view, int position) {
        Activity act = getParentActivity();
        Context appCtx = act != null ? act.getApplicationContext() : org.telegram.messenger.ApplicationLoader.applicationContext;
        if (position == freePremiumStickersRow) {
            boolean next = !ColgramFreePremiumStickers.isEnabled(appCtx);
            ColgramFreePremiumStickers.setEnabled(appCtx, next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
            ColgramUiKit.showNotice(this, R.drawable.msg_sticker,
                    next ? "Бесплатные Premium-стикеры включены" : "Бесплатные Premium-стикеры отключены", false);
        } else if (position == downloadSpeedBoostRow) {
            boolean next = !ColgramDesignConfig.isDownloadSpeedBoostEnabled();
            ColgramDesignConfig.setDownloadSpeedBoostEnabled(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
            ColgramUiKit.showNotice(this, R.drawable.msg_speed,
                    next ? "Ускорение скачивания файлов активно" : "Ускорение скачивания отключено", false);
        } else if (position == hidePremiumUpsellsRow) {
            boolean next = !ColgramPremiumConfig.isHidePremiumUpsellsEnabled();
            ColgramPremiumConfig.setHidePremiumUpsellsEnabled(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload);
            ColgramUiKit.showNotice(this, R.drawable.msg_block,
                    next ? "Навязчивые баннеры покупки Premium скрыты" : "Подсказки Telegram Premium возвращены", false);
        } else if (position == localProfileCosmeticsRow) {
            if (!canNavigateNow()) return;
            presentFragment(new ColgramLocalProfileActivity());
        } else if (position == fakeChatPremiumEmojiRow) {
            if (!canNavigateNow()) return;
            presentFragment(new ColgramFakeChatListActivity());
        } else if (position == kolitiGuideTipRow) {
            ColgramGuideSheet.show(ColgramPremiumActivity.this, "premium");
        } else if (position == savedTagsToggleRow) {
            boolean next = !ColgramPremiumConfig.isSavedTagsEnabled();
            ColgramPremiumConfig.setSavedTagsEnabled(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.savedReactionTagsUpdate, 0L);
            if (next) {
                MessagesController.getInstance(currentAccount).getSavedReactionTags(0L, true);
            }
            ColgramUiKit.showNotice(this, R.drawable.msg_reactions,
                    next ? "Нативные теги в Избранном включены" : "Теги в Избранном отключены", false);
        } else if (position == savedTagsExportRow) {
            if (act == null) return;
            String json = ColgramSavedTagsStore.exportJson(currentAccount);
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Colgram Saved Tags", json));
            }
            int count = ColgramSavedTagsStore.getTotalTaggedMessagesCount(currentAccount);
            ColgramUiKit.showHudBanner(act, "Теги скопированы",
                    "В буфере JSON для " + count + " сообщений из Избранного",
                    R.drawable.msg_copy, ColgramMenuChrome.COLOR_EMERALD);
        } else if (position == savedTagsImportRow) {
            if (act == null) return;
            ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_download,
                    "Импорт тегов Избранного",
                    "Вставьте JSON-бэкап, экспортированный из Colgram Premium+",
                    "[{\"msgId\":123,\"emoji\":\"⭐\",\"label\":\"Важное\"}]",
                    "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                    false, false, false, "Импортировать",
                    val -> {
                        if (isFinishing() || getParentActivity() == null) return;
                        int imported = ColgramSavedTagsStore.importJson(act, currentAccount, val);
                        if (imported > 0) {
                            NotificationCenter.getInstance(currentAccount).postNotificationName(
                                    NotificationCenter.savedReactionTagsUpdate, 0L);
                            MessagesController.getInstance(currentAccount).getSavedReactionTags(0L, true);
                        }
                        updateRows();
                        ColgramUiKit.showNotice(this, R.drawable.msg_check_s,
                                imported > 0 ? ("Импортировано тегов: " + imported) : "Новых тегов не найдено",
                                imported == 0);
                    }, null, null);
        } else if (position == blockAdsRow) {
            boolean next = !ColgramPremiumConfig.isBlockSponsoredAdsEnabled();
            ColgramPremiumConfig.setBlockSponsoredAdsEnabled(next);
            if (next) {
                VideoAds.colgramClearCache();
                for (int acc = 0; acc < UserConfig.MAX_ACCOUNT_COUNT; acc++) {
                    if (UserConfig.getInstance(acc).isClientActivated()) {
                        MessagesController.getInstance(acc).colgramPurgeSponsoredAds();
                    }
                }
            }
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
        } else if (position == bypassNoForwardsRow) {
            boolean next = !ColgramPremiumConfig.isBypassNoForwardsEnabled();
            ColgramPremiumConfig.setBypassNoForwardsEnabled(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
        } else if (position == localSttRow) {
            boolean next = !ColgramPremiumConfig.isLocalVoiceTranscribeEnabled();
            ColgramPremiumConfig.setLocalVoiceTranscribeEnabled(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
        } else if (position == localSttFirstRow) {
            boolean next = !ColgramPremiumConfig.isLocalVoiceTranscribeLocalFirst();
            ColgramPremiumConfig.setLocalVoiceTranscribeLocalFirst(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
        } else if (position == localTranslatorRow) {
            boolean next = !ColgramPremiumConfig.isLocalTranslatorEnabled();
            ColgramPremiumConfig.setLocalTranslatorEnabled(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
        } else if (position == hideStoriesRow) {
            boolean next = !ColgramPremiumConfig.isHideStoriesEnabled();
            ColgramPremiumConfig.setHideStoriesEnabled(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.storiesEnabledUpdate);
            ColgramUiKit.showNotice(this, R.drawable.msg_stories_archive,
                    next ? "Лента историй скрыта" : "Лента историй возвращена", false);
        } else if (position == autoHideArchiveRow) {
            boolean next = !ColgramPremiumConfig.isAutoHideArchiveEnabled();
            ColgramPremiumConfig.setAutoHideArchiveEnabled(next);
            if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
            if (listAdapter != null && heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.dialogsNeedReload);
        } else if (position == startFolderRow) {
            showStartFolderPicker();
        } else if (position == doubleTapReactionRow) {
            showDoubleTapReactionPicker();
        } else if (position == appIconsRow) {
            showLauncherIconPicker();
        } else if (position == infiniteStorageRow) {
            if (!canNavigateNow()) return;
            presentFragment(new ColgramFilesActivity());
        } else if (position == ghostHubRow) {
            if (!canNavigateNow()) return;
            presentFragment(ColgramSettingsActivity.forCategory(ColgramSettingsActivity.CATEGORY_PRIVACY));
        } else if (position == antiSpamHubRow) {
            if (!canNavigateNow()) return;
            presentFragment(new ColgramAntiSpamActivity());
        } else if (position == defenderHubRow) {
            if (!canNavigateNow()) return;
            presentFragment(new ColgramDefenderActivity());
        }
    }

    private void showStartFolderPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        ArrayList<MessagesController.DialogFilter> filters = getMessagesController().getDialogFilters();
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        final List<Integer> ids = new ArrayList<>();
        int curId = ColgramPremiumConfig.getDefaultStartFolderId();

        items.add(new ColgramUiKit.ChoiceItem("Все чаты (по умолчанию)", "Открывать основной список",
                R.drawable.msg_folders, ColgramMenuChrome.COLOR_BLUE, curId == 0, false, null));
        ids.add(0);

        if (filters != null) {
            for (MessagesController.DialogFilter f : filters) {
                if (f == null || f.isDefault() || f.id <= 0) continue;
                items.add(new ColgramUiKit.ChoiceItem(f.name, "Папка #" + f.id,
                        R.drawable.msg_folders, ColgramMenuChrome.COLOR_VIOLET, curId == f.id, false, null));
                ids.add(f.id);
            }
        }
        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_folders,
                "Стартовая папка при входе", "Какую вкладку открывать первой", items, idx -> {
                    if (idx >= 0 && idx < ids.size()) {
                        ColgramPremiumConfig.setDefaultStartFolderId(ids.get(idx));
                        updateRows();
                        ColgramUiKit.showNotice(this, R.drawable.msg_folders,
                                "Стартовая вкладка: " + items.get(idx).title, false);
                    }
                });
    }

    private void showDoubleTapReactionPicker() {
        Activity act = getParentActivity();
        if (act == null) return;
        final String cur = ColgramPremiumConfig.getLocalDoubleTapReaction();
        final String[] values = {"", "❤", "👍", "🔥", "⚡", "🎉", "😢", "disabled"};
        final String[] titles = {
                "По умолчанию Telegram", "❤️ Сердце", "👍 Класс", "🔥 Огонь",
                "⚡ Молния", "🎉 Праздник", "😢 Грусть", "Отключить двойной тап"
        };
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            boolean sel = values[i].equals(cur);
            items.add(new ColgramUiKit.ChoiceItem(titles[i], null, R.drawable.msg_reactions,
                    ColgramMenuChrome.COLOR_ROSE, sel, "disabled".equals(values[i]), null));
        }
        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_reactions,
                "Быстрая реакция двойным тапом", "Работает локально без Telegram Premium", items, idx -> {
                    if (idx >= 0 && idx < values.length) {
                        ColgramPremiumConfig.setLocalDoubleTapReaction(values[idx]);
                        updateRows();
                    }
                });
    }

    private void showLauncherIconPicker() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final LauncherIconController.LauncherIcon[] icons = LauncherIconController.LauncherIcon.values();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
        final int selectorColor = Theme.getColor(Theme.key_listSelector, resourceProvider);
        int dividerColor = Theme.getColor(Theme.key_divider, resourceProvider);
        if (dividerColor == 0) dividerColor = pal.borderSubtle;

        LinearLayout listWrap = new LinearLayout(act);
        listWrap.setOrientation(LinearLayout.VERTICAL);
        listWrap.setBackground(ColgramUiKit.makeRoundedBg(pal.chipSurface, ColgramUiKit.CARD_RADIUS_DP, 0, 0f));
        if (Build.VERSION.SDK_INT >= 21) {
            listWrap.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), AndroidUtilities.dp(ColgramUiKit.CARD_RADIUS_DP));
                }
            });
            listWrap.setClipToOutline(true);
        }

        final org.telegram.ui.ActionBar.BottomSheet[] sheetRef = new org.telegram.ui.ActionBar.BottomSheet[1];
        for (int i = 0; i < icons.length; i++) {
            final LauncherIconController.LauncherIcon icon = icons[i];
            final boolean active = LauncherIconController.isEnabled(icon);

            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(11), AndroidUtilities.dp(14), AndroidUtilities.dp(11));
            row.setBackground(Theme.createSelectorDrawable(selectorColor, Theme.RIPPLE_MASK_ALL));

            // Render real layered adaptive icon (icon.background + icon.foreground, clipped rounded square, zero SRC_IN tint)
            FrameLayout iconPreview = new FrameLayout(act);
            if (Build.VERSION.SDK_INT >= 21) {
                iconPreview.setOutlineProvider(new ViewOutlineProvider() {
                    @Override
                    public void getOutline(View view, Outline outline) {
                        outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), AndroidUtilities.dp(10));
                    }
                });
                iconPreview.setClipToOutline(true);
            }
            ImageView bgIv = new ImageView(act);
            bgIv.setImageResource(icon.background);
            bgIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            bgIv.setColorFilter(null);
            iconPreview.addView(bgIv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            ImageView fgIv = new ImageView(act);
            fgIv.setImageResource(icon.foreground);
            fgIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            fgIv.setColorFilter(null);
            iconPreview.addView(fgIv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            row.addView(iconPreview, LayoutHelper.createLinear(38, 38, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

            LinearLayout texts = new LinearLayout(act);
            texts.setOrientation(LinearLayout.VERTICAL);
            row.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView tvTitle = new TextView(act);
            tvTitle.setText(LocaleController.getString(icon.title));
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            tvTitle.setTypeface(active ? AndroidUtilities.bold() : AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
            tvTitle.setTextColor(active ? pal.accentPrimary : pal.textPrimary);
            texts.addView(tvTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView tvSub = new TextView(act);
            tvSub.setText(icon.premium ? "Разблокировано в Colgram Premium+" : "Стандартная иконка");
            tvSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            tvSub.setTextColor(pal.textSecondary);
            texts.addView(tvSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            if (icon.premium) {
                TextView pill = ColgramUiKit.makePillChip(
                        act, "PLUS",
                        ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x24 : 0x14),
                        pal.accentPrimary, 0);
                row.addView(pill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                        Gravity.CENTER_VERTICAL, 8, 0, active ? 6 : 0, 0));
            }
            if (active) {
                ImageView checkIv = new ImageView(act);
                checkIv.setImageResource(R.drawable.msg_check_s);
                checkIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                checkIv.setColorFilter(pal.accentPrimary, PorterDuff.Mode.SRC_IN);
                row.addView(checkIv, LayoutHelper.createLinear(22, 22, Gravity.CENTER_VERTICAL, 4, 0, 2, 0));
            }

            row.setOnClickListener(v -> {
                if (sheetRef[0] != null) {
                    sheetRef[0].dismiss();
                }
                LauncherIconController.setIcon(icon);
                updateRows();
                ColgramUiKit.showNotice(this, R.drawable.msg_theme,
                        "Иконка изменена: " + LocaleController.getString(icon.title), false);
            });
            listWrap.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            if (i < icons.length - 1) {
                View sep = new View(act);
                sep.setBackgroundColor(dividerColor);
                listWrap.addView(sep, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 64, 0, 0, 0));
            }
        }

        sheetRef[0] = ColgramUiKit.showCustomViewSheet(
                act, resourceProvider, R.drawable.msg_theme,
                "Иконка приложения", "Все встроенные иконки открыты без подписки",
                listWrap, null, null, null, null,
                LocaleController.getString(R.string.Cancel), false, false);
    }

    private String formatStartFolderSummary() {
        int id = ColgramPremiumConfig.getDefaultStartFolderId();
        if (id <= 0) return "Все чаты";
        ArrayList<MessagesController.DialogFilter> filters = getMessagesController().getDialogFilters();
        if (filters != null) {
            for (MessagesController.DialogFilter f : filters) {
                if (f != null && f.id == id) return f.name;
            }
        }
        return "Папка #" + id;
    }

    private String formatReactionSummary() {
        String rx = ColgramPremiumConfig.getLocalDoubleTapReaction();
        if ("disabled".equals(rx)) return "Отключено";
        return TextUtils.isEmpty(rx) ? "По умолчанию Telegram" : ("Локальная: " + rx);
    }

    private String formatActiveIconSummary() {
        for (LauncherIconController.LauncherIcon icon : LauncherIconController.LauncherIcon.values()) {
            if (LauncherIconController.isEnabled(icon)) {
                return LocaleController.getString(icon.title) + " · все иконки открыты";
            }
        }
        return "По умолчанию · все иконки открыты";
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        ListAdapter(Context ctx) {
            this.mContext = ctx;
            setHasStableIds(true);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getItemCount() {
            return rowCount;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int vt = holder.getItemViewType();
            return vt == 1 || vt == 3;
        }

        @Override
        public int getItemViewType(int position) {
            if (position == heroRow) return 5;
            if (position == unlocksHeaderRow || position == savedHeaderRow || position == adsLimitsHeaderRow
                    || position == voiceTranslateHeaderRow || position == comfortHeaderRow
                    || position == privacyStorageHeaderRow) {
                return 0;
            }
            if (position == unlocksSectionRow || position == savedSectionRow || position == adsLimitsSectionRow
                    || position == voiceTranslateSectionRow || position == comfortSectionRow) {
                return 2;
            }
            if (position == footerInfoRow) return 4;
            if (position == localProfileCosmeticsRow || position == fakeChatPremiumEmojiRow
                    || position == kolitiGuideTipRow
                    || position == savedTagsExportRow || position == savedTagsImportRow
                    || position == startFolderRow || position == doubleTapReactionRow
                    || position == appIconsRow || position == infiniteStorageRow
                    || position == ghostHubRow || position == antiSpamHubRow || position == defenderHubRow) {
                return 3;
            }
            return 1;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            View v;
            switch (viewType) {
                case 5:
                    v = new ColgramMenuChrome.HeroBannerCell(mContext);
                    v.setTag(RecyclerListView.TAG_NOT_SECTION);
                    break;
                case 0:
                    v = new HeaderCell(mContext, resourceProvider);
                    break;
                case 2:
                    v = new ShadowSectionCell(mContext, resourceProvider);
                    break;
                case 3:
                    v = new TextDetailSettingsCell(mContext);
                    break;
                case 4:
                    v = new TextInfoPrivacyCell(mContext, resourceProvider);
                    break;
                case 1:
                default:
                    v = new TextCheckCell(mContext, resourceProvider);
                    break;
            }
            return new RecyclerListView.Holder(v);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, null);
            if (position == heroRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_premium_hub");
            } else if (position == freePremiumStickersRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_premium_stickers");
            } else if (position == localTranslatorRow || position == localSttRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_premium_translate");
            } else if (position == savedTagsToggleRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_premium_tags");
            } else if (position == downloadSpeedBoostRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_premium_speed");
            }
            int type = holder.getItemViewType();
            boolean divider = position + 1 < rowCount
                    && getItemViewType(position + 1) != 2
                    && getItemViewType(position + 1) != 4
                    && getItemViewType(position + 1) != 0;

            if (type == 5) {
                ColgramMenuChrome.HeroBannerCell hero = (ColgramMenuChrome.HeroBannerCell) holder.itemView;
                Context ctx = mContext != null ? mContext : org.telegram.messenger.ApplicationLoader.applicationContext;
                boolean freeStickers = ColgramFreePremiumStickers.isEnabled(ctx);
                boolean speedBoost = ColgramDesignConfig.isDownloadSpeedBoostEnabled();
                int activeCount = ColgramPremiumConfig.getActiveFeatureCount(freeStickers, speedBoost);
                int taggedCount = ColgramSavedTagsStore.getTotalTaggedMessagesCount(currentAccount);
                hero.bind(
                        R.drawable.msg_reactions,
                        ColgramMenuChrome.COLOR_VIOLET,
                        "Colgram Premium+",
                        "Бесплатные локальные функции Telegram Premium",
                        "АКТИВНО: " + activeCount,
                        freeStickers ? "Стикеры FREE" : "Стикеры выкл",
                        ColgramPremiumConfig.isBlockSponsoredAdsEnabled() ? "Без рекламы" : "Реклама вкл",
                        "Тегов: " + taggedCount + " · " + (ColgramBuildFlags.KOLITI_ENABLED ? "Koliti STT" : "Локальный STT")
                );
            } else if (type == 0) {
                HeaderCell hc = (HeaderCell) holder.itemView;
                if (position == unlocksHeaderRow) {
                    hc.setText("Бесплатный Premium-центр");
                    ColgramMenuChrome.styleHeader(hc, ColgramMenuChrome.COLOR_AMBER, 0xFFFBBF24);
                } else if (position == savedHeaderRow) {
                    hc.setText("Избранное и теги");
                    ColgramMenuChrome.styleHeader(hc, ColgramMenuChrome.COLOR_VIOLET, 0xFFA78BFA);
                } else if (position == adsLimitsHeaderRow) {
                    hc.setText("Без рекламы и лимитов");
                    ColgramMenuChrome.styleHeader(hc, ColgramMenuChrome.COLOR_CRIMSON, 0xFFFB7185);
                } else if (position == voiceTranslateHeaderRow) {
                    hc.setText("Голос и перевод");
                    ColgramMenuChrome.styleHeader(hc, ColgramMenuChrome.COLOR_CYAN, 0xFF22D3EE);
                } else if (position == comfortHeaderRow) {
                    hc.setText("Персонализация и комфорт");
                    ColgramMenuChrome.styleHeader(hc, ColgramMenuChrome.COLOR_EMERALD, 0xFF34D399);
                } else if (position == privacyStorageHeaderRow) {
                    hc.setText("Приватность, призрак и ∞-хранилище");
                    ColgramMenuChrome.styleHeader(hc, ColgramMenuChrome.COLOR_BLUE, 0xFF60A5FA);
                }
            } else if (type == 1) {
                TextCheckCell tc = (TextCheckCell) holder.itemView;
                Context ctx = mContext != null ? mContext : org.telegram.messenger.ApplicationLoader.applicationContext;
                if (position == freePremiumStickersRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_AMBER, R.drawable.msg_sticker);
                    tc.setTextAndValueAndCheck("Бесплатные Premium-стикеры",
                            "Отправка любых Premium-стикеров в реальных чатах без подписки",
                            ColgramFreePremiumStickers.isEnabled(ctx), true, divider);
                } else if (position == downloadSpeedBoostRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_EMERALD, R.drawable.msg_speed);
                    tc.setTextAndValueAndCheck("Ускорение скачивания файлов",
                            "Максимальные потоки загрузки без лимита скорости Telegram",
                            ColgramDesignConfig.isDownloadSpeedBoostEnabled(), true, divider);
                } else if (position == hidePremiumUpsellsRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.msg_block);
                    tc.setTextAndValueAndCheck("Скрывать баннеры покупки Premium",
                            "Убирает промо-строки, напоминания и подсказки подписки в списке и чатах",
                            ColgramPremiumConfig.isHidePremiumUpsellsEnabled(), true, divider);
                } else if (position == savedTagsToggleRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_VIOLET, R.drawable.msg_reactions);
                    tc.setTextAndValueAndCheck("Нативные теги в Избранном",
                            "Родные теги Telegram под сообщениями, фильтр в поиске и свои названия",
                            ColgramPremiumConfig.isSavedTagsEnabled(), true, divider);
                } else if (position == blockAdsRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.msg_block);
                    tc.setTextAndValueAndCheck("Блокировщик рекламы Telegram Ads",
                            "Скрывает спонсорские посты в каналах, ботах и поиске на 100%",
                            ColgramPremiumConfig.isBlockSponsoredAdsEnabled(), true, divider);
                } else if (position == bypassNoForwardsRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_AMBER, R.drawable.msg_copy);
                    tc.setTextAndValueAndCheck("Копирование и сохранение при запрете",
                            "Обход ограничения noforwards для текста, медиа и пересылки",
                            ColgramPremiumConfig.isBypassNoForwardsEnabled(), true, divider);
                } else if (position == localSttRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_CYAN, R.drawable.input_mic);
                    tc.setTextAndValueAndCheck("Расшифровка голосовых и кружков (STT)",
                            ColgramBuildFlags.KOLITI_ENABLED
                                    ? "Офлайн Vosk/Sherpa (Koliti) или системный распознаватель при лимите"
                                    : "Автоподхват локального распознавателя Android 13+ при лимите сервера",
                            ColgramPremiumConfig.isLocalVoiceTranscribeEnabled(), true, divider);
                } else if (position == localSttFirstRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_TEAL, R.drawable.msg_voicechat);
                    tc.setTextAndValueAndCheck("Сначала локально (без запроса на сервер)",
                            "Сразу расшифровывать на устройстве, не тратя пробные попытки",
                            ColgramPremiumConfig.isLocalVoiceTranscribeLocalFirst(), true, divider);
                } else if (position == localTranslatorRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_translate);
                    tc.setTextAndValueAndCheck("Мгновенный перевод сообщений и всего чата",
                            "Панель «Перевести чат» в 1 тап и локальный перевод без лимитов Premium",
                            ColgramPremiumConfig.isLocalTranslatorEnabled(), true, divider);
                } else if (position == hideStoriesRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_stories_archive);
                    tc.setTextAndValueAndCheck("Скрыть ленту историй (Stories)",
                            "Убирает верхнюю панель историй в списке чатов",
                            ColgramPremiumConfig.isHideStoriesEnabled(), true, divider);
                } else if (position == autoHideArchiveRow) {
                    ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_SLATE, R.drawable.msg_folders);
                    tc.setTextAndValueAndCheck("Автоматически скрывать Архив",
                            "Скрывает строку Архива при открытии списка чатов",
                            ColgramPremiumConfig.isAutoHideArchiveEnabled(), true, divider);
                }
            } else if (type == 3) {
                TextDetailSettingsCell td = (TextDetailSettingsCell) holder.itemView;
                if (position == localProfileCosmeticsRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Локальный профиль и косметика",
                            "Звезда Premium, эмодзи-статус, цвет профиля, ответов и подарки",
                            R.drawable.msg_settings_premium, ColgramMenuChrome.COLOR_VIOLET, divider, true);
                } else if (position == fakeChatPremiumEmojiRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Фейк-чаты и Premium-эмодзи",
                            "Все кастомные эмодзи и реакции Telegram разблокированы в FakeChat",
                            R.drawable.msg_emoji_smiles, ColgramMenuChrome.COLOR_BLUE, divider, true);
                } else if (position == kolitiGuideTipRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Подсказка Колити · Пошаговый гайд",
                            "Колити-учитель покажет бесплатные стикеры, перевод чатов, Ghost Stories и защиту",
                            R.drawable.msg_info, ColgramMenuChrome.COLOR_CYAN, divider, true);
                } else if (position == savedTagsExportRow) {
                    int tagged = ColgramSavedTagsStore.getTotalTaggedMessagesCount(currentAccount);
                    ColgramMenuChrome.applyDetailIcon(td, "Экспорт тегов Избранного (JSON)",
                            "Сохранено тегов для " + tagged + " сообщений · скопировать в буфер",
                            R.drawable.msg_copy, ColgramMenuChrome.COLOR_EMERALD, divider, false);
                } else if (position == savedTagsImportRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Импорт тегов Избранного",
                            "Восстановить локальные теги из JSON-резервной копии",
                            R.drawable.msg_download, ColgramMenuChrome.COLOR_BLUE, divider, false);
                } else if (position == startFolderRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Стартовая папка при открытии",
                            formatStartFolderSummary(),
                            R.drawable.msg_folders, ColgramMenuChrome.COLOR_VIOLET, divider, true);
                } else if (position == doubleTapReactionRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Быстрая реакция двойным тапом",
                            formatReactionSummary(),
                            R.drawable.msg_reactions, ColgramMenuChrome.COLOR_ROSE, divider, true);
                } else if (position == appIconsRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Иконки приложения",
                            formatActiveIconSummary(),
                            R.drawable.msg_theme, ColgramMenuChrome.COLOR_INDIGO, divider, true);
                } else if (position == infiniteStorageRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Облачное хранилище и кэш",
                            org.colgram.core.ColgramStorageCapEnforcer.formatSingularSettingsSubtitle(mContext),
                            R.drawable.msg_folders, ColgramMenuChrome.COLOR_AMBER, divider, true);
                } else if (position == ghostHubRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Режим призрака и Анти-Удаление",
                            "Скрытие прочтения, печати, онлайна, историй и сейф удалённых",
                            R.drawable.msg_secret, ColgramMenuChrome.COLOR_CRIMSON, divider, true);
                } else if (position == antiSpamHubRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Антиспам, Анти-Пинг и Colemailer",
                            "Очистка спам-упоминаний, рассылки и защита от «317 @»",
                            R.drawable.msg_block, ColgramMenuChrome.COLOR_CRIMSON, divider, true);
                } else if (position == defenderHubRow) {
                    ColgramMenuChrome.applyDetailIcon(td, "Бот-защитник Telegram",
                            ColgramConfig.isDefenderEnabled() ? "Авто-аудит и закрытие утечек активны" : "Выключен",
                            R.drawable.outline_shield_check, ColgramMenuChrome.COLOR_EMERALD, divider, true);
                }
            } else if (type == 4) {
                ((TextInfoPrivacyCell) holder.itemView).setText(
                        "Все функции Colgram Premium+ реализованы честно на стороне клиента без обмана сервера "
                                + "и работают на обычном аккаунте Telegram.");
            }
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> list = new ArrayList<>();
        list.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND,
                null, null, null, null, Theme.key_windowBackgroundGray));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_SELECTOR,
                null, null, null, null, Theme.key_listSelector));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{HeaderCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlueHeader));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText2));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"checkBox"}, null, null, null, Theme.key_switchTrack));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"checkBox"}, null, null, null, Theme.key_switchTrackChecked));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextDetailSettingsCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextDetailSettingsCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText2));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_BACKGROUNDFILTER,
                new Class[]{TextInfoPrivacyCell.class}, null, null, null, Theme.key_windowBackgroundGrayShadow));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextInfoPrivacyCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText4));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR,
                new Class[]{View.class}, Theme.dividerPaint, null, null, Theme.key_divider));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{ColgramMenuChrome.HeroBannerCell.class}, null, null, () -> {
            if (listView != null) {
                for (int i = 0; i < listView.getChildCount(); i++) {
                    View ch = listView.getChildAt(i);
                    if (ch instanceof ColgramMenuChrome.HeroBannerCell) {
                        ((ColgramMenuChrome.HeroBannerCell) ch).updateTheme();
                    }
                }
            }
            ColgramMenuChrome.styleActionBar(actionBar);
        }, Theme.key_windowBackgroundWhite));
        return list;
    }
}

package org.telegram.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramLocalProfileStore;
import org.colgram.core.ColgramLocalProfileStore.BackdropPreset;
import org.colgram.core.ColgramLocalProfileStore.CosmeticsSpec;
import org.colgram.core.ColgramLocalProfileStore.FallbackModelPreset;
import org.colgram.core.ColgramLocalProfileStore.LocalGiftSpec;
import org.colgram.core.ColgramThemePolicy;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DocumentObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SvgHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RLottieDrawable;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Stars.StarsController;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * ColgramLocalProfileActivity — Native Telegram-styled Studio for Local Profile Gifts
 * and Visual Profile Cosmetics ("Спец. настройки профиля и подарки").
 *
 * All changes are strictly local (client-side preview only; visible only on this device).
 * Master toggle defaults to OFF per account. Uses ColgramMenuChrome + ColgramUiKit exclusively
 * for all bottom sheets, confirmations, inputs, and status notices.
 */
public class ColgramLocalProfileActivity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {

    private static final int VIEW_TYPE_PREVIEW = 0;
    private static final int VIEW_TYPE_HEADER = 1;
    private static final int VIEW_TYPE_CHECK = 2;
    private static final int VIEW_TYPE_DETAIL = 3;
    private static final int VIEW_TYPE_GIFT_ROW = 4;
    private static final int VIEW_TYPE_INFO = 5;
    private static final int VIEW_TYPE_SHADOW = 6;

    private static final String[] PEER_COLOR_NAMES = {
            "Красный", "Оранжевый", "Фиолетовый", "Зелёный",
            "Голубой", "Синий", "Розовый", "Багровый",
            "Янтарный", "Глубокий фиолет", "Изумрудный", "Бирюзовый",
            "Кобальт", "Ягодный", "Стальной", "Золотой"
    };

    private RecyclerListView listView;
    private ListAdapter adapter;
    private SelectAnimatedEmojiDialog.SelectAnimatedEmojiDialogWindow activeEmojiPopup;
    private long pendingEditGiftId;
    private Runnable pendingCatalogRefresh;

    private int rowCount;
    private int previewRow;
    private int sectionControlRow;
    private int masterToggleRow;
    private int menuShortcutRow;
    private int openOwnProfileRow;
    private int sectionGiftsRow;
    private int addGiftRow;
    private int giftsStartRow;
    private int giftsEndRow;
    private int emptyGiftsInfoRow;
    private int sectionCosmeticsRow;
    private int premiumBadgeRow;
    private int verifiedModeRow;
    private int emojiStatusRow;
    private int profileColorRow;
    private int profilePatternRow;
    private int accentColorRow;
    private int accentPatternRow;
    private int starRatingRow;
    private int bioOverrideRow;
    private int sectionBackupRow;
    private int exportJsonRow;
    private int importJsonRow;
    private int resetAccountRow;
    private int infoRow;
    private int footerShadowRow;

    private List<LocalGiftSpec> cachedGifts = new ArrayList<>();

    public ColgramLocalProfileActivity() {
        super();
    }

    public void setPendingEditGiftId(long localId) {
        this.pendingEditGiftId = localId;
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        Context ctx = getContext();
        if (ctx != null) {
            ColgramLocalProfileStore.init(ctx);
        }
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.starGiftsLoaded);
        try {
            StarsController sc = StarsController.getInstance(currentAccount);
            if (sc != null && sc.gifts.isEmpty() && !sc.giftsLoading) {
                sc.loadStarGifts();
            }
        } catch (Throwable ignored) {}
        updateRows();
        return true;
    }

    @Override
    public void onFragmentDestroy() {
        dismissActiveEmojiPopup();
        pendingCatalogRefresh = null;
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.starGiftsLoaded);
        super.onFragmentDestroy();
    }

    @Override
    public void clearViews() {
        dismissActiveEmojiPopup();
        pendingCatalogRefresh = null;
        super.clearViews();
        listView = null;
        adapter = null;
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.starGiftsLoaded) {
            if (pendingCatalogRefresh != null) {
                pendingCatalogRefresh.run();
            }
            refreshList();
        }
    }

    private void dismissActiveEmojiPopup() {
        if (activeEmojiPopup != null) {
            try {
                activeEmojiPopup.dismiss();
            } catch (Throwable ignored) {}
            activeEmojiPopup = null;
        }
    }

    private void updateRows() {
        cachedGifts = ColgramLocalProfileStore.getGifts(currentAccount);
        rowCount = 0;
        previewRow = rowCount++;

        sectionControlRow = rowCount++;
        masterToggleRow = rowCount++;
        menuShortcutRow = rowCount++;
        openOwnProfileRow = rowCount++;

        sectionGiftsRow = rowCount++;
        addGiftRow = rowCount++;
        if (cachedGifts.isEmpty()) {
            giftsStartRow = -1;
            giftsEndRow = -1;
            emptyGiftsInfoRow = rowCount++;
        } else {
            giftsStartRow = rowCount;
            rowCount += cachedGifts.size();
            giftsEndRow = rowCount;
            emptyGiftsInfoRow = -1;
        }

        sectionCosmeticsRow = rowCount++;
        premiumBadgeRow = rowCount++;
        verifiedModeRow = rowCount++;
        emojiStatusRow = rowCount++;
        profileColorRow = rowCount++;
        profilePatternRow = rowCount++;
        accentColorRow = rowCount++;
        accentPatternRow = rowCount++;
        starRatingRow = rowCount++;
        bioOverrideRow = rowCount++;

        sectionBackupRow = rowCount++;
        exportJsonRow = rowCount++;
        importJsonRow = rowCount++;
        resetAccountRow = rowCount++;

        infoRow = rowCount++;
        footerShadowRow = rowCount++;
    }

    private void refreshList() {
        updateRows();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private void applyAndRefresh() {
        ColgramLocalProfileHelper.notifyProfileUpdated(currentAccount);
        refreshList();
    }

    @Override
    public View createView(Context context) {
        ColgramLocalProfileStore.init(context);

        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Профиль и подарки");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });
        ColgramMenuChrome.styleActionBar(actionBar);

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(ColgramAeroStyler.Palette.resolve().sheetBgBottom);
        fragmentView = root;

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        ColgramMenuChrome.setupTelegramSectionsList(listView);

        adapter = new ListAdapter(context);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((view, position) -> handleItemClick(position));
        listView.setOnItemLongClickListener((view, position) -> handleItemLongClick(position));

        root.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        if (pendingEditGiftId > 0L) {
            final long editId = pendingEditGiftId;
            pendingEditGiftId = 0L;
            root.post(() -> {
                if (isFinishing() || getParentActivity() == null) return;
                LocalGiftSpec spec = ColgramLocalProfileStore.getGiftById(currentAccount, editId);
                if (spec != null) {
                    showGiftEditorSheet(spec);
                }
            });
        }
        return fragmentView;
    }

    private void handleItemClick(int position) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;

        if (position == masterToggleRow) {
            boolean next = !ColgramLocalProfileStore.isEnabled(currentAccount);
            ColgramLocalProfileStore.setEnabled(currentAccount, next);
            applyAndRefresh();
            ColgramUiKit.showNotice(this, next
                    ? "Локальное оформление включено (видите только вы)"
                    : "Локальное оформление выключено", false);
        } else if (position == menuShortcutRow) {
            CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
            c.showProfileMenuShortcut = !c.showProfileMenuShortcut;
            ColgramLocalProfileStore.setCosmetics(currentAccount, c);
            applyAndRefresh();
        } else if (position == openOwnProfileRow) {
            long selfId = UserConfig.getInstance(currentAccount).getClientUserId();
            if (selfId > 0L) {
                Bundle args = new Bundle();
                args.putLong("user_id", selfId);
                args.putBoolean("my_profile", true);
                presentFragment(new ProfileActivity(args));
            }
        } else if (position == addGiftRow) {
            showGiftEditorSheet(null);
        } else if (giftsStartRow >= 0 && position >= giftsStartRow && position < giftsEndRow) {
            int idx = position - giftsStartRow;
            if (idx >= 0 && idx < cachedGifts.size()) {
                showGiftEditorSheet(cachedGifts.get(idx));
            }
        } else if (position == premiumBadgeRow) {
            CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
            c.premiumBadge = !c.premiumBadge;
            ColgramLocalProfileStore.setCosmetics(currentAccount, c);
            ensureEnabledIfCosmeticChanged(c.premiumBadge);
            applyAndRefresh();
        } else if (position == verifiedModeRow) {
            showVerifiedModeSheet();
        } else if (position == emojiStatusRow) {
            showEmojiStatusSheet();
        } else if (position == profileColorRow) {
            showProfileColorSheet();
        } else if (position == profilePatternRow) {
            showPatternPickerSheet(true);
        } else if (position == accentColorRow) {
            showAccentColorSheet();
        } else if (position == accentPatternRow) {
            showPatternPickerSheet(false);
        } else if (position == starRatingRow) {
            showStarRatingEditorSheet();
        } else if (position == bioOverrideRow) {
            showBioOverrideSheet();
        } else if (position == exportJsonRow) {
            String json = ColgramLocalProfileStore.exportAccountJson(currentAccount);
            try {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("ColgramLocalProfile", json));
                }
                ColgramUiKit.showNotice(this, "Профиль и подарки скопированы в JSON", false);
            } catch (Throwable t) {
                ColgramUiKit.showNotice(this, "Не удалось скопировать JSON", true);
            }
        } else if (position == importJsonRow) {
            ColgramUiKit.showInputSheet(
                    act, getResourceProvider(), R.drawable.msg_download,
                    "Импорт профиля (JSON)",
                    "Вставьте ранее сохранённый JSON локального профиля и подарков",
                    "{\"schema\":1,...}", "",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                    false, false, false, "Импортировать",
                    val -> {
                        boolean ok = ColgramLocalProfileStore.importAccountJson(currentAccount, val);
                        if (ok) {
                            applyAndRefresh();
                            ColgramUiKit.showNotice(this, "Локальный профиль импортирован", false);
                        } else {
                            ColgramUiKit.showNotice(this, "Некорректный формат JSON", true);
                        }
                    }, null, null);
        } else if (position == resetAccountRow) {
            ColgramUiKit.showConfirmSheet(
                    act, getResourceProvider(), R.drawable.msg_clear,
                    "Сбросить локальный профиль?",
                    "Все локальные подарки, значки, цвета и настройки для этого аккаунта будут удалены. Серверные данные Telegram не изменяются.",
                    "Сбросить", true,
                    () -> {
                        ColgramLocalProfileStore.resetAccount(currentAccount);
                        applyAndRefresh();
                        ColgramUiKit.showNotice(this, "Локальный профиль сброшен", false);
                    }, "Отмена", null);
        }
    }

    private boolean handleItemLongClick(int position) {
        if (giftsStartRow >= 0 && position >= giftsStartRow && position < giftsEndRow) {
            int idx = position - giftsStartRow;
            if (idx >= 0 && idx < cachedGifts.size()) {
                LocalGiftSpec spec = cachedGifts.get(idx);
                TL_stars.SavedStarGift built = ColgramLocalProfileHelper.buildSavedStarGift(currentAccount, spec);
                if (built != null) {
                    ColgramLocalProfileHelper.openLocalGiftSheet(this, currentAccount, built);
                    return true;
                }
            }
        }
        return false;
    }

    private void ensureEnabledIfCosmeticChanged(boolean activeChange) {
        if (activeChange && !ColgramLocalProfileStore.isEnabled(currentAccount)) {
            ColgramLocalProfileStore.setEnabled(currentAccount, true);
        }
    }

    // -------------------------------------------------------------------------
    // 3-Tab Gift Creator / Editor Sheet
    // -------------------------------------------------------------------------

    private void showGiftEditorSheet(final LocalGiftSpec existing) {
        final Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();

        final boolean isEdit = existing != null && existing.localId > 0L;
        final LocalGiftSpec draft = isEdit ? existing.copy() : new LocalGiftSpec();
        if (!isEdit) {
            draft.num = Math.min(ColgramLocalProfileStore.MAX_GIFT_NUM, 100 + ColgramLocalProfileStore.getGiftCount(currentAccount) * 7 + 1);
            draft.pinnedToTop = ColgramLocalProfileStore.getPinnedGifts(currentAccount).size() < 6;
            draft.dateSec = (int) (System.currentTimeMillis() / 1000L);
        }

        final LinearLayout content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);

        // Live Gift Preview Card
        final LinearLayout previewCard = new LinearLayout(act);
        previewCard.setOrientation(LinearLayout.HORIZONTAL);
        previewCard.setGravity(Gravity.CENTER_VERTICAL);
        previewCard.setPadding(dp(12), dp(12), dp(12), dp(12));
        content.addView(previewCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        final FrameLayout thumbWrap = new FrameLayout(act);
        previewCard.addView(thumbWrap, LayoutHelper.createLinear(58, 58, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

        final BackupImageView thumbImage = new BackupImageView(act);
        thumbImage.setAspectFit(true);
        thumbWrap.addView(thumbImage, LayoutHelper.createFrame(44, 44, Gravity.CENTER));

        final LinearLayout previewMeta = new LinearLayout(act);
        previewMeta.setOrientation(LinearLayout.VERTICAL);
        previewCard.addView(previewMeta, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        final TextView previewTitle = new TextView(act);
        previewTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        previewTitle.setTypeface(AndroidUtilities.bold());
        previewMeta.addView(previewTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final TextView previewSub = new TextView(act);
        previewSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        previewMeta.addView(previewSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        final Runnable updatePreview = () -> {
            GradientDrawable bg = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[]{0xFF000000 | draft.centerRgb, 0xFF000000 | draft.edgeRgb}
            );
            bg.setCornerRadius(dp(14));
            previewCard.setBackground(bg);

            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(0x28FFFFFF);
            badgeBg.setCornerRadius(dp(12));
            thumbWrap.setBackground(badgeBg);

            TLRPC.Document doc = ColgramLocalProfileHelper.resolveGiftDocument(currentAccount, draft);
            if (doc != null) {
                bindDocumentToBackupImageView(thumbImage, doc, 44);
            } else {
                thumbImage.setImageDrawable(ColgramLocalProfileHelper.createOfflineGiftDrawable(draft.fallbackRawKey, dp(44)));
            }

            int ink = ColgramThemePolicy.contrastInkOn(0xFF000000 | draft.centerRgb);
            String titleStr = TextUtils.isEmpty(draft.title) ? "Подарок" : draft.title;
            previewTitle.setText(draft.isUnique ? (titleStr + " #" + draft.num) : titleStr);
            previewTitle.setTextColor(ink);
            String kindStr = draft.isUnique ? ("Коллекционный · " + draft.backdropName) : (draft.limited ? "Лимитированный" : "Обычный");
            previewSub.setText(kindStr + (draft.pinnedToTop ? " · Закреплён в шапке" : ""));
            previewSub.setTextColor(ColgramUiKit.withAlpha(ink, 0xCC));
        };

        // 3-Tab Model Source Selector
        content.addView(makeSectionLabel(act, pal, "Модель подарка (3 источника)"),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        final int[] activeTab = {draft.catalogGiftId != 0L ? 0 : (draft.modelDocId > 0L ? 1 : 2)};
        final LinearLayout tabBar = new LinearLayout(act);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        content.addView(tabBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final TextView[] tabButtons = new TextView[3];
        final String[] tabLabels = {"Каталог TG", "Коллекции", "Офлайн (12)"};

        final FrameLayout tabContentHost = new FrameLayout(act);
        content.addView(tabContentHost, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        // Form fields
        final EditTextBoldCursor titleInput = ColgramUiKit.makeStyledEditText(
                act, getResourceProvider(), pal, "Название подарка", draft.title,
                InputType.TYPE_CLASS_TEXT, true);
        final EditTextBoldCursor modelInput = ColgramUiKit.makeStyledEditText(
                act, getResourceProvider(), pal, "Название модели", draft.modelName,
                InputType.TYPE_CLASS_TEXT, true);
        final EditTextBoldCursor numInput = ColgramUiKit.makeStyledEditText(
                act, getResourceProvider(), pal, "Номер (#1..999999)", String.valueOf(draft.num),
                InputType.TYPE_CLASS_NUMBER, true);
        final EditTextBoldCursor issuedInput = ColgramUiKit.makeStyledEditText(
                act, getResourceProvider(), pal, "Выпущено", String.valueOf(draft.availabilityIssued),
                InputType.TYPE_CLASS_NUMBER, true);
        final EditTextBoldCursor totalInput = ColgramUiKit.makeStyledEditText(
                act, getResourceProvider(), pal, "Всего тираж", String.valueOf(draft.availabilityTotal),
                InputType.TYPE_CLASS_NUMBER, true);
        final EditTextBoldCursor senderInput = ColgramUiKit.makeStyledEditText(
                act, getResourceProvider(), pal, "Имя отправителя (пусто = Анонимно)",
                draft.senderAnonymous ? "" : draft.senderName,
                InputType.TYPE_CLASS_TEXT, true);
        final EditTextBoldCursor msgInput = ColgramUiKit.makeStyledEditText(
                act, getResourceProvider(), pal, "Подпись к подарку (необязательно)", draft.message,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, false);

        final Runnable[] renderTabContent = new Runnable[1];
        renderTabContent[0] = () -> {
            for (int i = 0; i < 3; i++) {
                boolean sel = activeTab[0] == i;
                int fill = sel ? pal.accentPrimary : pal.cardSurface;
                int txt = sel ? ColgramThemePolicy.contrastInkOn(fill) : pal.textSecondary;
                tabButtons[i].setTextColor(txt);
                tabButtons[i].setBackground(ColgramUiKit.makeRoundedBg(fill, 10f, sel ? 0 : pal.borderSubtle, sel ? 0f : 1f));
            }
            tabContentHost.removeAllViews();

            if (activeTab[0] == 0) {
                // Tab 0: Real Telegram Star Gifts Catalog
                StarsController sc = StarsController.getInstance(currentAccount);
                ArrayList<TL_stars.StarGift> catalog = new ArrayList<>();
                if (sc != null) {
                    if (!sc.sortedGifts.isEmpty()) catalog.addAll(sc.sortedGifts);
                    else if (!sc.gifts.isEmpty()) catalog.addAll(sc.gifts);
                    if (catalog.isEmpty() && !sc.giftsLoading) {
                        sc.loadStarGifts();
                    }
                }
                if (catalog.isEmpty()) {
                    LinearLayout emptyBox = ColgramUiKit.makeCard(act, pal, false);
                    TextView tv = new TextView(act);
                    tv.setText("Каталог подарков Telegram загружается или недоступен офлайн. Можно переключиться на «Офлайн (12)» или выбрать свой эмодзи во вкладке «Коллекции».");
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                    tv.setTextColor(pal.textSecondary);
                    emptyBox.addView(tv);
                    tabContentHost.addView(emptyBox, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                } else {
                    HorizontalScrollView hsv = new HorizontalScrollView(act);
                    hsv.setHorizontalScrollBarEnabled(false);
                    LinearLayout row = new LinearLayout(act);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    int limit = Math.min(catalog.size(), 48);
                    for (int i = 0; i < limit; i++) {
                        final TL_stars.StarGift cg = catalog.get(i);
                        if (cg == null) continue;
                        final TLRPC.Document doc = cg.getDocument();
                        boolean selected = draft.catalogGiftId == cg.id && cg.id != 0L;
                        LinearLayout card = makeModelChipCard(act, pal, selected, doc, null,
                                !TextUtils.isEmpty(cg.title) ? cg.title : ("#" + cg.id));
                        card.setOnClickListener(v -> {
                            draft.catalogGiftId = cg.id;
                            if (!TextUtils.isEmpty(cg.title)) {
                                draft.title = cg.title;
                                titleInput.setText(cg.title);
                            }
                            if (doc != null) {
                                draft.modelDocId = doc.id;
                                draft.modelDocB64 = ColgramLocalProfileHelper.serializeDocumentB64(doc);
                            }
                            if (cg.availability_total > 0) {
                                draft.availabilityTotal = cg.availability_total;
                                totalInput.setText(String.valueOf(cg.availability_total));
                            }
                            updatePreview.run();
                            renderTabContent[0].run();
                        });
                        row.addView(card, LayoutHelper.createLinear(76, 88, 0, 0, 8, 0));
                    }
                    hsv.addView(row);
                    tabContentHost.addView(hsv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                }
            } else if (activeTab[0] == 1) {
                // Tab 1: Collectible Models (starGiftUpgradePreview + Any Custom Emoji)
                LinearLayout colBox = new LinearLayout(act);
                colBox.setOrientation(LinearLayout.VERTICAL);

                LinearLayout actions = new LinearLayout(act);
                actions.setOrientation(LinearLayout.HORIZONTAL);

                TextView pickEmojiBtn = ColgramUiKit.makeCtaButton(act, "Выбрать стикер/эмодзи",
                        pal.accentPrimary, pal.onAccentPrimary, false, 0);
                pickEmojiBtn.setOnClickListener(v -> showInlineEmojiPicker(act, pickEmojiBtn, (docId, doc) -> {
                    if (docId != null && docId != 0L) {
                        draft.modelDocId = docId;
                        draft.catalogGiftId = 0L;
                        if (doc != null) {
                            draft.modelDocB64 = ColgramLocalProfileHelper.serializeDocumentB64(doc);
                        } else {
                            TLRPC.Document fetched = AnimatedEmojiDrawable.findDocument(currentAccount, docId);
                            draft.modelDocB64 = fetched != null ? ColgramLocalProfileHelper.serializeDocumentB64(fetched) : "";
                        }
                        updatePreview.run();
                    }
                }));

                TextView loadPreviewBtn = ColgramUiKit.makeCtaButton(act, "Модели апгрейда TG",
                        pal.cardSurface, pal.textPrimary, true, pal.borderSubtle);
                final LinearLayout previewModelsHost = new LinearLayout(act);
                previewModelsHost.setOrientation(LinearLayout.VERTICAL);

                loadPreviewBtn.setOnClickListener(v -> {
                    StarsController sc = StarsController.getInstance(currentAccount);
                    long probeGiftId = draft.catalogGiftId;
                    if (probeGiftId == 0L && sc != null) {
                        for (int i = 0; i < sc.gifts.size(); i++) {
                            TL_stars.StarGift g = sc.gifts.get(i);
                            if (g != null && g.can_upgrade) {
                                probeGiftId = g.id;
                                break;
                            }
                        }
                    }
                    if (probeGiftId == 0L || sc == null) {
                        ColgramUiKit.showNotice(ColgramLocalProfileActivity.this,
                                "Сначала выберите подарок в «Каталог TG» или используйте выбор эмодзи", false);
                        return;
                    }
                    sc.getStarGiftPreview(probeGiftId, preview -> {
                        ArrayList<TL_stars.starGiftAttributeModel> models = (preview != null && preview.sample_attributes != null)
                                ? StarsController.findAttributes(preview.sample_attributes, TL_stars.starGiftAttributeModel.class)
                                : null;
                        if (isFinishing() || models == null || models.isEmpty()) {
                            ColgramUiKit.showNotice(ColgramLocalProfileActivity.this,
                                    "Модели апгрейда для этого подарка недоступны", false);
                            return;
                        }
                        previewModelsHost.removeAllViews();
                        HorizontalScrollView hsv = new HorizontalScrollView(act);
                        hsv.setHorizontalScrollBarEnabled(false);
                        LinearLayout row = new LinearLayout(act);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        int lim = Math.min(models.size(), 36);
                        for (int i = 0; i < lim; i++) {
                            final TL_stars.starGiftAttributeModel m = models.get(i);
                            if (m == null || m.document == null) continue;
                            boolean sel = draft.modelDocId == m.document.id;
                            LinearLayout card = makeModelChipCard(act, pal, sel, m.document, null, m.name);
                            card.setOnClickListener(vv -> {
                                draft.modelName = m.name != null ? m.name : draft.modelName;
                                modelInput.setText(draft.modelName);
                                draft.modelDocId = m.document.id;
                                draft.modelDocB64 = ColgramLocalProfileHelper.serializeDocumentB64(m.document);
                                updatePreview.run();
                            });
                            row.addView(card, LayoutHelper.createLinear(76, 88, 0, 0, 8, 0));
                        }
                        hsv.addView(row);
                        previewModelsHost.addView(hsv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
                    });
                });

                LinearLayout btnPair = ColgramUiKit.buildAdaptiveActionButtons(act, loadPreviewBtn, pickEmojiBtn, 1f, 1.1f);
                colBox.addView(btnPair, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                colBox.addView(previewModelsHost, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                tabContentHost.addView(colBox, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            } else {
                // Tab 2: 12 Built-In Offline Lottie Models
                HorizontalScrollView hsv = new HorizontalScrollView(act);
                hsv.setHorizontalScrollBarEnabled(false);
                LinearLayout row = new LinearLayout(act);
                row.setOrientation(LinearLayout.HORIZONTAL);
                for (int i = 0; i < ColgramLocalProfileStore.FALLBACK_MODEL_PRESETS.size(); i++) {
                    final FallbackModelPreset preset = ColgramLocalProfileStore.FALLBACK_MODEL_PRESETS.get(i);
                    boolean sel = draft.modelDocId == 0L && TextUtils.isEmpty(draft.modelDocB64)
                            && preset.key.equals(draft.fallbackRawKey);
                    LinearLayout card = makeModelChipCard(act, pal, sel, null, preset.key, preset.title);
                    card.setOnClickListener(v -> {
                        draft.fallbackRawKey = preset.key;
                        draft.catalogGiftId = 0L;
                        draft.modelDocId = 0L;
                        draft.modelDocB64 = "";
                        draft.title = preset.title;
                        draft.modelName = preset.modelName;
                        titleInput.setText(preset.title);
                        modelInput.setText(preset.modelName);
                        if (preset.defaultBackdropIndex >= 0
                                && preset.defaultBackdropIndex < ColgramLocalProfileStore.BACKDROP_PRESETS.size()) {
                            draft.applyBackdropPreset(ColgramLocalProfileStore.BACKDROP_PRESETS.get(preset.defaultBackdropIndex));
                        }
                        updatePreview.run();
                        renderTabContent[0].run();
                    });
                    row.addView(card, LayoutHelper.createLinear(76, 88, 0, 0, 8, 0));
                }
                hsv.addView(row);
                tabContentHost.addView(hsv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
        };

        for (int i = 0; i < 3; i++) {
            final int tabIdx = i;
            TextView tb = new TextView(act);
            tb.setText(tabLabels[i]);
            tb.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            tb.setTypeface(AndroidUtilities.bold());
            tb.setGravity(Gravity.CENTER);
            tb.setPadding(dp(8), dp(8), dp(8), dp(8));
            tb.setOnClickListener(v -> {
                activeTab[0] = tabIdx;
                renderTabContent[0].run();
            });
            tabButtons[i] = tb;
            tabBar.addView(tb, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, i == 0 ? 0 : 6, 0, 0, 0));
        }

        pendingCatalogRefresh = () -> {
            if (activeTab[0] == 0) {
                renderTabContent[0].run();
            }
        };

        // Backdrop 24 Authentic Palettes + Custom HEX
        content.addView(makeSectionLabel(act, pal, "Фон карточки (24 палитры Telegram + HEX)"),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        final HorizontalScrollView backdropScroll = new HorizontalScrollView(act);
        backdropScroll.setHorizontalScrollBarEnabled(false);
        final LinearLayout backdropRow = new LinearLayout(act);
        backdropRow.setOrientation(LinearLayout.HORIZONTAL);
        backdropScroll.addView(backdropRow);
        content.addView(backdropScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        final Runnable[] renderBackdrops = new Runnable[1];
        renderBackdrops[0] = () -> {
            backdropRow.removeAllViews();
            for (int i = 0; i < ColgramLocalProfileStore.BACKDROP_PRESETS.size(); i++) {
                final BackdropPreset bp = ColgramLocalProfileStore.BACKDROP_PRESETS.get(i);
                boolean sel = draft.centerRgb == bp.centerRgb && draft.edgeRgb == bp.edgeRgb;
                LinearLayout sw = makeBackdropSwatch(act, pal, bp.centerRgb, bp.edgeRgb, bp.displayNameRu, sel);
                sw.setOnClickListener(v -> {
                    draft.applyBackdropPreset(bp);
                    updatePreview.run();
                    renderBackdrops[0].run();
                });
                backdropRow.addView(sw, LayoutHelper.createLinear(66, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
            }
            LinearLayout hexChip = makeBackdropSwatch(act, pal, draft.centerRgb, draft.edgeRgb, "HEX...", draft.backdropId == 0);
            hexChip.setOnClickListener(v -> showHexGradientSheet(
                    "Свой фон подарка (HEX)", draft.centerRgb, draft.edgeRgb,
                    (center, edge) -> {
                        draft.backdropId = 0;
                        draft.backdropName = "Custom " + ColgramLocalProfileStore.formatHexRgb(center);
                        draft.centerRgb = center;
                        draft.edgeRgb = edge;
                        draft.patternRgb = edge;
                        draft.textRgb = 0xFFFFFF;
                        updatePreview.run();
                        renderBackdrops[0].run();
                    }));
            backdropRow.addView(hexChip, LayoutHelper.createLinear(66, LayoutHelper.WRAP_CONTENT));
        };

        // Pattern + Rarity + Type chips
        final TextView uniquePill = makeToggleChip(act, pal, "Коллекционный", draft.isUnique);
        final TextView pinPill = makeToggleChip(act, pal, "Закрепить в шапке", draft.pinnedToTop);
        final TextView limitedPill = makeToggleChip(act, pal, "Лимитированный", draft.limited);
        final TextView patternPill = makeToggleChip(act, pal,
                draft.patternDocId != 0L ? "Узор: выбран" : "Выбрать узор", draft.patternDocId != 0L);
        final TextView rarityPill = makeToggleChip(act, pal, "Редкость: " + formatRarityLabel(draft), true);

        uniquePill.setOnClickListener(v -> {
            draft.isUnique = !draft.isUnique;
            styleToggleChip(uniquePill, pal, "Коллекционный", draft.isUnique);
            updatePreview.run();
        });
        pinPill.setOnClickListener(v -> {
            draft.pinnedToTop = !draft.pinnedToTop;
            styleToggleChip(pinPill, pal, "Закрепить в шапке", draft.pinnedToTop);
            updatePreview.run();
        });
        limitedPill.setOnClickListener(v -> {
            draft.limited = !draft.limited;
            styleToggleChip(limitedPill, pal, "Лимитированный", draft.limited);
            updatePreview.run();
        });
        patternPill.setOnClickListener(v -> showInlineEmojiPicker(act, patternPill, (docId, doc) -> {
            if (docId == null || docId == 0L) {
                draft.patternDocId = 0L;
                draft.patternDocB64 = "";
                draft.patternName = "";
            } else {
                draft.patternDocId = docId;
                draft.patternName = "Узор";
                if (doc != null) {
                    draft.patternDocB64 = ColgramLocalProfileHelper.serializeDocumentB64(doc);
                } else {
                    TLRPC.Document fetched = AnimatedEmojiDrawable.findDocument(currentAccount, docId);
                    draft.patternDocB64 = fetched != null ? ColgramLocalProfileHelper.serializeDocumentB64(fetched) : "";
                }
            }
            styleToggleChip(patternPill, pal, draft.patternDocId != 0L ? "Узор: выбран" : "Выбрать узор", draft.patternDocId != 0L);
        }));
        rarityPill.setOnClickListener(v -> showRarityPickerSheet(draft, () ->
                styleToggleChip(rarityPill, pal, "Редкость: " + formatRarityLabel(draft), true)));

        HorizontalScrollView chipsScroll = new HorizontalScrollView(act);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipsRow = new LinearLayout(act);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.addView(uniquePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        chipsRow.addView(pinPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        chipsRow.addView(limitedPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        chipsRow.addView(patternPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        chipsRow.addView(rarityPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        chipsScroll.addView(chipsRow);
        content.addView(chipsScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        // Inputs
        content.addView(ColgramUiKit.makeInputContainer(act, pal, titleInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        content.addView(ColgramUiKit.makeInputContainer(act, pal, modelInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        LinearLayout numRow = new LinearLayout(act);
        numRow.setOrientation(LinearLayout.HORIZONTAL);
        numRow.addView(ColgramUiKit.makeInputContainer(act, pal, numInput, false),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        numRow.addView(ColgramUiKit.makeInputContainer(act, pal, issuedInput, false),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        numRow.addView(ColgramUiKit.makeInputContainer(act, pal, totalInput, false),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        content.addView(numRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        content.addView(ColgramUiKit.makeInputContainer(act, pal, senderInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        content.addView(ColgramUiKit.makeInputContainer(act, pal, msgInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        updatePreview.run();
        renderTabContent[0].run();
        renderBackdrops[0].run();

        BottomSheet sheet = ColgramUiKit.showCustomViewSheet(
                act, getResourceProvider(), R.drawable.menu_gift,
                isEdit ? "Редактировать подарок" : "Добавить локальный подарок",
                "Видите только вы · без отправки на сервер Telegram",
                content,
                isEdit ? "Сохранить" : "Добавить",
                s -> {
                    String t = titleInput.getText() != null ? titleInput.getText().toString().trim() : "";
                    draft.title = TextUtils.isEmpty(t) ? "Подарок" : t;
                    String m = modelInput.getText() != null ? modelInput.getText().toString().trim() : "";
                    draft.modelName = TextUtils.isEmpty(m) ? draft.title : m;
                    draft.num = parseIntClamped(numInput.getText(), 1, ColgramLocalProfileStore.MIN_GIFT_NUM, ColgramLocalProfileStore.MAX_GIFT_NUM);
                    draft.availabilityIssued = parseIntClamped(issuedInput.getText(), 1000, 1, 10000000);
                    draft.availabilityTotal = parseIntClamped(totalInput.getText(), 10000, draft.availabilityIssued, 10000000);
                    String sn = senderInput.getText() != null ? senderInput.getText().toString().trim() : "";
                    draft.senderAnonymous = TextUtils.isEmpty(sn);
                    draft.senderName = sn;
                    draft.message = msgInput.getText() != null ? msgInput.getText().toString().trim() : "";

                    if (isEdit) {
                        ColgramLocalProfileStore.updateGift(currentAccount, draft);
                    } else {
                        ColgramLocalProfileStore.addGift(currentAccount, draft);
                        if (!ColgramLocalProfileStore.isEnabled(currentAccount)) {
                            ColgramLocalProfileStore.setEnabled(currentAccount, true);
                        }
                    }
                    applyAndRefresh();
                    ColgramUiKit.showNotice(ColgramLocalProfileActivity.this,
                            isEdit ? "Подарок обновлён" : "Локальный подарок добавлен", false);
                    return true;
                },
                isEdit ? "Предпросмотр карточки" : null,
                isEdit ? s -> {
                    TL_stars.SavedStarGift built = ColgramLocalProfileHelper.buildSavedStarGift(currentAccount, draft);
                    if (built != null) {
                        ColgramLocalProfileHelper.openLocalGiftSheet(ColgramLocalProfileActivity.this, currentAccount, built);
                    }
                    return false;
                } : null,
                "Отмена",
                true, false
        );
        if (sheet != null) {
            sheet.setOnDismissListener(d -> pendingCatalogRefresh = null);
        }
    }

    private void showRarityPickerSheet(LocalGiftSpec draft, Runnable onChanged) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(new ColgramUiKit.ChoiceItem("Проценты (‰)", "Например 1.5% (15 промилле)", R.drawable.msg_customize, 0,
                ColgramLocalProfileStore.RARITY_PERMILLE.equals(draft.rarityKind), false, null));
        items.add(new ColgramUiKit.ChoiceItem("Uncommon", "Необычная редкость", R.drawable.menu_stars_gift, ColgramMenuChrome.COLOR_EMERALD,
                ColgramLocalProfileStore.RARITY_UNCOMMON.equals(draft.rarityKind), false, null));
        items.add(new ColgramUiKit.ChoiceItem("Rare", "Редкий коллекционный атрибут", R.drawable.menu_stars_gift, ColgramMenuChrome.COLOR_BLUE,
                ColgramLocalProfileStore.RARITY_RARE.equals(draft.rarityKind), false, null));
        items.add(new ColgramUiKit.ChoiceItem("Epic", "Эпическая редкость", R.drawable.menu_stars_gift, ColgramMenuChrome.COLOR_VIOLET,
                ColgramLocalProfileStore.RARITY_EPIC.equals(draft.rarityKind), false, null));
        items.add(new ColgramUiKit.ChoiceItem("Legendary", "Легендарная редкость", R.drawable.menu_stars_gift, ColgramMenuChrome.COLOR_AMBER,
                ColgramLocalProfileStore.RARITY_LEGENDARY.equals(draft.rarityKind), false, null));

        ColgramUiKit.showChoiceSheet(act, getResourceProvider(), R.drawable.menu_stars_gift,
                "Редкость атрибутов", "Отображается в таблице карточки подарка", items, idx -> {
                    if (idx == 0) {
                        draft.rarityKind = ColgramLocalProfileStore.RARITY_PERMILLE;
                        ColgramUiKit.showInputSheet(act, getResourceProvider(), R.drawable.msg_customize,
                                "Промилле (1–1000)", "10 = 1.0%, 15 = 1.5%, 5 = 0.5%",
                                "15", String.valueOf(draft.rarityPermille),
                                InputType.TYPE_CLASS_NUMBER, false, false, true, "Применить",
                                val -> {
                                    draft.rarityPermille = parseIntClamped(val, 15, 1, 1000);
                                    if (onChanged != null) onChanged.run();
                                }, null, null);
                    } else if (idx == 1) {
                        draft.rarityKind = ColgramLocalProfileStore.RARITY_UNCOMMON;
                        if (onChanged != null) onChanged.run();
                    } else if (idx == 2) {
                        draft.rarityKind = ColgramLocalProfileStore.RARITY_RARE;
                        if (onChanged != null) onChanged.run();
                    } else if (idx == 3) {
                        draft.rarityKind = ColgramLocalProfileStore.RARITY_EPIC;
                        if (onChanged != null) onChanged.run();
                    } else if (idx == 4) {
                        draft.rarityKind = ColgramLocalProfileStore.RARITY_LEGENDARY;
                        if (onChanged != null) onChanged.run();
                    }
                });
    }

    // -------------------------------------------------------------------------
    // Cosmetics Pickers
    // -------------------------------------------------------------------------

    private void showVerifiedModeSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        CosmeticsSpec cur = ColgramLocalProfileStore.getCosmetics(currentAccount);
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(new ColgramUiKit.ChoiceItem("Выключено", "Использовать реальный статус аккаунта", R.drawable.msg_clear, 0,
                ColgramLocalProfileStore.VERIFIED_NONE.equals(cur.verifiedMode), false, null));
        items.add(new ColgramUiKit.ChoiceItem("Официальная галочка Telegram", "Синяя галочка верификации рядом с именем", R.drawable.verified_area, ColgramMenuChrome.COLOR_BLUE,
                ColgramLocalProfileStore.VERIFIED_OFFICIAL.equals(cur.verifiedMode), false, null));
        items.add(new ColgramUiKit.ChoiceItem("Свой значок верификации + подпись", "Кастомный эмодзи слева от имени и строка подтверждения", R.drawable.msg_emoji_smiles, ColgramMenuChrome.COLOR_VIOLET,
                ColgramLocalProfileStore.VERIFIED_CUSTOM.equals(cur.verifiedMode), false, null));

        ColgramUiKit.showChoiceSheet(act, getResourceProvider(), R.drawable.verified_area,
                "Значок верификации", "Локальный предпросмотр в вашем профиле и списках", items, idx -> {
                    CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
                    if (idx == 0) {
                        c.verifiedMode = ColgramLocalProfileStore.VERIFIED_NONE;
                        ColgramLocalProfileStore.setCosmetics(currentAccount, c);
                        applyAndRefresh();
                    } else if (idx == 1) {
                        c.verifiedMode = ColgramLocalProfileStore.VERIFIED_OFFICIAL;
                        ColgramLocalProfileStore.setCosmetics(currentAccount, c);
                        ensureEnabledIfCosmeticChanged(true);
                        applyAndRefresh();
                    } else if (idx == 2) {
                        showCustomVerificationEditorSheet();
                    }
                });
    }

    private void showCustomVerificationEditorSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
        final long[] pickedDoc = {c.customBadgeDocId};

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView pickIconBtn = ColgramUiKit.makeCtaButton(act,
                pickedDoc[0] != 0L ? "Иконка выбрана · сменить" : "Выбрать иконку (эмодзи)",
                pal.cardSurface, pal.accentPrimary, true, ColgramUiKit.withAlpha(pal.accentPrimary, 0x55));
        pickIconBtn.setOnClickListener(v -> showInlineEmojiPicker(act, pickIconBtn, (docId, doc) -> {
            pickedDoc[0] = docId != null ? docId : 0L;
            pickIconBtn.setText(pickedDoc[0] != 0L ? "Иконка выбрана · сменить" : "Выбрать иконку (эмодзи)");
        }));
        box.addView(pickIconBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        EditTextBoldCursor descInput = ColgramUiKit.makeStyledEditText(act, getResourceProvider(), pal,
                "Текст подтверждения (под блоком «О себе»)", c.customBadgeText,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, false);
        box.addView(ColgramUiKit.makeInputContainer(act, pal, descInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ColgramUiKit.showCustomViewSheet(act, getResourceProvider(), R.drawable.msg_emoji_smiles,
                "Свой значок верификации", "Отображается локально только на вашем устройстве",
                box, "Сохранить", s -> {
                    CosmeticsSpec upd = ColgramLocalProfileStore.getCosmetics(currentAccount);
                    upd.verifiedMode = ColgramLocalProfileStore.VERIFIED_CUSTOM;
                    upd.customBadgeDocId = pickedDoc[0];
                    upd.customBadgeText = descInput.getText() != null ? descInput.getText().toString().trim() : "";
                    ColgramLocalProfileStore.setCosmetics(currentAccount, upd);
                    ensureEnabledIfCosmeticChanged(true);
                    applyAndRefresh();
                    return true;
                }, null, null, "Отмена", true, false);
    }

    private void showEmojiStatusSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        CosmeticsSpec cur = ColgramLocalProfileStore.getCosmetics(currentAccount);
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of("Выбрать любой эмодзи-статус", "Без подписки Telegram Premium (локально)", R.drawable.menu_feature_status));
        items.add(ColgramUiKit.ChoiceItem.of("Надеть локальный коллекционный подарок", "Использует модель и фон из вашего списка подарков", R.drawable.menu_gift));
        if (cur.emojiStatusDocId != 0L || cur.emojiStatusCollectibleGiftId > 0L) {
            items.add(ColgramUiKit.ChoiceItem.destructive("Сбросить локальный эмодзи-статус", "Вернуть стандартный статус", R.drawable.msg_clear));
        }

        ColgramUiKit.showChoiceSheet(act, getResourceProvider(), R.drawable.menu_feature_status,
                "Локальный эмодзи-статус", "Отображается в шапке профиля, чатах и списке диалогов", items, idx -> {
                    if (idx == 0) {
                        showInlineEmojiPicker(act, fragmentView, (docId, doc) -> {
                            CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
                            c.emojiStatusDocId = docId != null ? docId : 0L;
                            c.emojiStatusCollectibleGiftId = 0L;
                            ColgramLocalProfileStore.setCosmetics(currentAccount, c);
                            ensureEnabledIfCosmeticChanged(c.emojiStatusDocId != 0L);
                            applyAndRefresh();
                        });
                    } else if (idx == 1) {
                        showWearLocalCollectibleSheet();
                    } else if (idx == 2) {
                        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
                        c.emojiStatusDocId = 0L;
                        c.emojiStatusCollectibleGiftId = 0L;
                        ColgramLocalProfileStore.setCosmetics(currentAccount, c);
                        applyAndRefresh();
                    }
                });
    }

    private void showWearLocalCollectibleSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        List<LocalGiftSpec> gifts = ColgramLocalProfileStore.getGifts(currentAccount);
        List<LocalGiftSpec> wearable = new ArrayList<>();
        for (LocalGiftSpec g : gifts) {
            if (g != null && g.isUnique && (g.modelDocId != 0L || !TextUtils.isEmpty(g.modelDocB64) || g.catalogGiftId != 0L)) {
                wearable.add(g);
            }
        }
        if (wearable.isEmpty()) {
            ColgramUiKit.showNotice(this, "Сначала добавьте коллекционный подарок со стикером из каталога или эмодзи", false);
            return;
        }
        CosmeticsSpec cur = ColgramLocalProfileStore.getCosmetics(currentAccount);
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        for (LocalGiftSpec g : wearable) {
            items.add(new ColgramUiKit.ChoiceItem(
                    g.title + " #" + g.num,
                    g.backdropName + " · " + g.modelName,
                    R.drawable.menu_gift,
                    0xFF000000 | g.centerRgb,
                    cur.emojiStatusCollectibleGiftId == g.localId,
                    false,
                    null));
        }
        ColgramUiKit.showChoiceSheet(act, getResourceProvider(), R.drawable.menu_gift,
                "Надеть коллекционный подарок", "Установит стикер подарка и фон как локальный статус", items, idx -> {
                    LocalGiftSpec picked = wearable.get(idx);
                    CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
                    c.emojiStatusCollectibleGiftId = picked.localId;
                    c.emojiStatusDocId = picked.modelDocId;
                    ColgramLocalProfileStore.setCosmetics(currentAccount, c);
                    ensureEnabledIfCosmeticChanged(true);
                    applyAndRefresh();
                });
    }

    private void showProfileColorSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        CosmeticsSpec cur = ColgramLocalProfileStore.getCosmetics(currentAccount);
        MessagesController.PeerColors pc = MessagesController.getInstance(currentAccount).profilePeerColors;
        if (pc == null || pc.colors.isEmpty()) {
            pc = ColgramLocalProfileHelper.getFallbackProfilePeerColors();
        }
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(new ColgramUiKit.ChoiceItem("По умолчанию", "Не переопределять фон шапки", R.drawable.msg_clear, 0,
                cur.profileColorId == ColgramLocalProfileStore.PROFILE_COLOR_UNSET, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Свой градиент (HEX)",
                cur.profileColorId == ColgramLocalProfileStore.PROFILE_COLOR_CUSTOM
                        ? (ColgramLocalProfileStore.formatHexRgb(cur.profileCustomCenterRgb) + " → " + ColgramLocalProfileStore.formatHexRgb(cur.profileCustomEdgeRgb))
                        : "Задать любые 2 HEX-цвета шапки",
                R.drawable.msg_palette, ColgramMenuChrome.COLOR_VIOLET,
                cur.profileColorId == ColgramLocalProfileStore.PROFILE_COLOR_CUSTOM, false, null));

        final List<Integer> ids = new ArrayList<>();
        int count = Math.min(pc.colors.size(), 16);
        for (int i = 0; i < count; i++) {
            MessagesController.PeerColor col = pc.colors.get(i);
            if (col == null) continue;
            ids.add(col.id);
            String label = col.id >= 0 && col.id < PEER_COLOR_NAMES.length
                    ? PEER_COLOR_NAMES[col.id]
                    : ("Палитра #" + col.id);
            items.add(new ColgramUiKit.ChoiceItem(label, "Официальная палитра Telegram #" + col.id,
                    R.drawable.menu_profile_colors, col.getColor1(),
                    cur.profileColorId == col.id, false, null));
        }

        ColgramUiKit.showChoiceSheet(act, getResourceProvider(), R.drawable.menu_profile_colors,
                "Цвет шапки профиля", "Мгновенный локальный предпросмотр", items, idx -> {
                    CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
                    if (idx == 0) {
                        c.profileColorId = ColgramLocalProfileStore.PROFILE_COLOR_UNSET;
                        ColgramLocalProfileStore.setCosmetics(currentAccount, c);
                        applyAndRefresh();
                    } else if (idx == 1) {
                        int defC = c.profileCustomCenterRgb != 0 ? c.profileCustomCenterRgb : 0x5B7DA6;
                        int defE = c.profileCustomEdgeRgb != 0 ? c.profileCustomEdgeRgb : 0x344B6E;
                        showHexGradientSheet("Свой градиент шапки профиля", defC, defE, (center, edge) -> {
                            CosmeticsSpec u = ColgramLocalProfileStore.getCosmetics(currentAccount);
                            u.profileColorId = ColgramLocalProfileStore.PROFILE_COLOR_CUSTOM;
                            u.profileCustomCenterRgb = center;
                            u.profileCustomEdgeRgb = edge;
                            ColgramLocalProfileStore.setCosmetics(currentAccount, u);
                            ensureEnabledIfCosmeticChanged(true);
                            applyAndRefresh();
                        });
                    } else {
                        int colorIdx = idx - 2;
                        if (colorIdx >= 0 && colorIdx < ids.size()) {
                            c.profileColorId = ids.get(colorIdx);
                            ColgramLocalProfileStore.setCosmetics(currentAccount, c);
                            ensureEnabledIfCosmeticChanged(true);
                            applyAndRefresh();
                        }
                    }
                });
    }

    private void showAccentColorSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        CosmeticsSpec cur = ColgramLocalProfileStore.getCosmetics(currentAccount);
        MessagesController.PeerColors nc = MessagesController.getInstance(currentAccount).peerColors;
        if (nc == null || nc.colors.isEmpty()) {
            nc = MessagesController.PeerColors.createDefaultFallback(MessagesController.PeerColors.TYPE_NAME);
        }
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(new ColgramUiKit.ChoiceItem("По умолчанию", "Стандартный цвет аккаунта", R.drawable.msg_clear, 0,
                cur.accentColorId == ColgramLocalProfileStore.ACCENT_COLOR_UNSET, false, null));

        final List<Integer> ids = new ArrayList<>();
        int count = Math.min(nc.colors.size(), 16);
        for (int i = 0; i < count; i++) {
            MessagesController.PeerColor col = nc.colors.get(i);
            if (col == null) continue;
            ids.add(col.id);
            String label = col.id >= 0 && col.id < PEER_COLOR_NAMES.length
                    ? PEER_COLOR_NAMES[col.id]
                    : ("Акцент #" + col.id);
            items.add(new ColgramUiKit.ChoiceItem(label, "Цвет имени, цитат и ответов #" + col.id,
                    R.drawable.msg_colors, col.getColor1(),
                    cur.accentColorId == col.id, false, null));
        }
        ColgramUiKit.showChoiceSheet(act, getResourceProvider(), R.drawable.msg_colors,
                "Цвет имени и ответов", "Локальный акцент вашего профиля", items, idx -> {
                    CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
                    if (idx == 0) {
                        c.accentColorId = ColgramLocalProfileStore.ACCENT_COLOR_UNSET;
                    } else {
                        int ci = idx - 1;
                        if (ci >= 0 && ci < ids.size()) {
                            c.accentColorId = ids.get(ci);
                            ensureEnabledIfCosmeticChanged(true);
                        }
                    }
                    ColgramLocalProfileStore.setCosmetics(currentAccount, c);
                    applyAndRefresh();
                });
    }

    private void showPatternPickerSheet(final boolean forProfileBackdrop) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        CosmeticsSpec cur = ColgramLocalProfileStore.getCosmetics(currentAccount);
        long currentDocId = forProfileBackdrop ? cur.profilePatternDocId : cur.accentPatternDocId;
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of("Выбрать эмодзи-узор", "Любой эмодзи из наборов Telegram", R.drawable.msg_emoji_smiles));
        if (currentDocId != 0L) {
            items.add(ColgramUiKit.ChoiceItem.destructive("Убрать узор", "Вернуть чистый фон без паттерна", R.drawable.msg_clear));
        }
        ColgramUiKit.showChoiceSheet(act, getResourceProvider(), R.drawable.msg_emoji_smiles,
                forProfileBackdrop ? "Узор шапки профиля" : "Узор цитат и ответов",
                "Локальный фоновый паттерн", items, idx -> {
                    if (idx == 0) {
                        showInlineEmojiPicker(act, fragmentView, (docId, doc) -> {
                            CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
                            long val = docId != null ? docId : 0L;
                            if (forProfileBackdrop) c.profilePatternDocId = val;
                            else c.accentPatternDocId = val;
                            ColgramLocalProfileStore.setCosmetics(currentAccount, c);
                            ensureEnabledIfCosmeticChanged(val != 0L);
                            applyAndRefresh();
                        });
                    } else if (idx == 1) {
                        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
                        if (forProfileBackdrop) c.profilePatternDocId = 0L;
                        else c.accentPatternDocId = 0L;
                        ColgramLocalProfileStore.setCosmetics(currentAccount, c);
                        applyAndRefresh();
                    }
                });
    }

    private void showStarRatingEditorSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
        final boolean[] enabledFlag = {c.starRatingEnabled};

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView toggleBtn = makeToggleChip(act, pal,
                enabledFlag[0] ? "Локальный рейтинг: ВКЛ" : "Локальный рейтинг: ВЫКЛ", enabledFlag[0]);
        toggleBtn.setOnClickListener(v -> {
            enabledFlag[0] = !enabledFlag[0];
            styleToggleChip(toggleBtn, pal,
                    enabledFlag[0] ? "Локальный рейтинг: ВКЛ" : "Локальный рейтинг: ВЫКЛ", enabledFlag[0]);
        });
        box.addView(toggleBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        EditTextBoldCursor levelIn = ColgramUiKit.makeStyledEditText(act, getResourceProvider(), pal,
                "Уровень (например 10)", String.valueOf(c.starRatingLevel), InputType.TYPE_CLASS_NUMBER, true);
        EditTextBoldCursor starsIn = ColgramUiKit.makeStyledEditText(act, getResourceProvider(), pal,
                "Количество очков звёзд", String.valueOf(c.starRatingStars), InputType.TYPE_CLASS_NUMBER, true);
        box.addView(ColgramUiKit.makeInputContainer(act, pal, levelIn, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        box.addView(ColgramUiKit.makeInputContainer(act, pal, starsIn, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ColgramUiKit.showCustomViewSheet(act, getResourceProvider(), R.drawable.filled_rating_crown,
                "Локальный рейтинг звёзд", "Показывает значок уровня в шапке профиля (локально)",
                box, "Сохранить", s -> {
                    CosmeticsSpec upd = ColgramLocalProfileStore.getCosmetics(currentAccount);
                    upd.starRatingEnabled = enabledFlag[0];
                    upd.starRatingLevel = parseIntClamped(levelIn.getText(), 1, 1, 999);
                    upd.starRatingStars = parseLongClamped(starsIn.getText(), 100L, 0L, 1000000000L);
                    ColgramLocalProfileStore.setCosmetics(currentAccount, upd);
                    ensureEnabledIfCosmeticChanged(upd.starRatingEnabled);
                    applyAndRefresh();
                    return true;
                }, null, null, "Отмена", true, false);
    }

    private void showBioOverrideSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(currentAccount);
        ColgramUiKit.showInputSheet(
                act, getResourceProvider(), R.drawable.msg_edit,
                "Локальное «О себе» (Bio)",
                "Отображается только на этом устройстве · реальное Bio на сервере не меняется",
                "Введите текст для предпросмотра...", c.bioOverride,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                false, false, false, "Сохранить",
                val -> {
                    CosmeticsSpec upd = ColgramLocalProfileStore.getCosmetics(currentAccount);
                    upd.bioOverride = val != null ? val.trim() : "";
                    ColgramLocalProfileStore.setCosmetics(currentAccount, upd);
                    ensureEnabledIfCosmeticChanged(!TextUtils.isEmpty(upd.bioOverride));
                    applyAndRefresh();
                },
                TextUtils.isEmpty(c.bioOverride) ? null : "Очистить",
                val -> {
                    CosmeticsSpec upd = ColgramLocalProfileStore.getCosmetics(currentAccount);
                    upd.bioOverride = "";
                    ColgramLocalProfileStore.setCosmetics(currentAccount, upd);
                    applyAndRefresh();
                });
    }

    private interface OnHexPicked {
        void onPicked(int centerRgb, int edgeRgb);
    }

    private void showHexGradientSheet(String title, int initialCenter, int initialEdge, OnHexPicked cb) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        EditTextBoldCursor centerIn = ColgramUiKit.makeStyledEditText(act, getResourceProvider(), pal,
                "Центральный цвет (#RRGGBB)", ColgramLocalProfileStore.formatHexRgb(initialCenter),
                InputType.TYPE_CLASS_TEXT, true);
        EditTextBoldCursor edgeIn = ColgramUiKit.makeStyledEditText(act, getResourceProvider(), pal,
                "Цвет краёв (#RRGGBB)", ColgramLocalProfileStore.formatHexRgb(initialEdge),
                InputType.TYPE_CLASS_TEXT, true);
        box.addView(ColgramUiKit.makeInputContainer(act, pal, centerIn, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        box.addView(ColgramUiKit.makeInputContainer(act, pal, edgeIn, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ColgramUiKit.showCustomViewSheet(act, getResourceProvider(), R.drawable.msg_palette,
                title, "Формат HEX, например #7C3AED и #3B1E7D",
                box, "Применить", s -> {
                    int cRgb = ColgramLocalProfileStore.parseHexRgb(
                            centerIn.getText() != null ? centerIn.getText().toString() : null, initialCenter);
                    int eRgb = ColgramLocalProfileStore.parseHexRgb(
                            edgeIn.getText() != null ? edgeIn.getText().toString() : null, initialEdge);
                    if (cb != null) cb.onPicked(cRgb, eRgb);
                    return true;
                }, null, null, "Отмена", true, false);
    }

    private interface OnEmojiDocPicked {
        void onPicked(Long docId, TLRPC.Document document);
    }

    private void showInlineEmojiPicker(Activity act, View anchor, OnEmojiDocPicked cb) {
        if (act == null || act.isFinishing()) return;
        dismissActiveEmojiPopup();
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        final SelectAnimatedEmojiDialog.SelectAnimatedEmojiDialogWindow[] winRef = new SelectAnimatedEmojiDialog.SelectAnimatedEmojiDialogWindow[1];
        SelectAnimatedEmojiDialog dialogView = new SelectAnimatedEmojiDialog(
                ColgramLocalProfileActivity.this,
                act,
                true,
                null,
                SelectAnimatedEmojiDialog.TYPE_SET_REPLY_ICON,
                true,
                getResourceProvider(),
                16,
                pal.accentPrimary
        ) {
            @Override
            protected void onEmojiSelected(View emojiView, Long documentId, TLRPC.Document document, TL_stars.TL_starGiftUnique gift, Integer until) {
                if (winRef[0] != null) {
                    try { winRef[0].dismiss(); } catch (Throwable ignored) {}
                }
                activeEmojiPopup = null;
                if (cb != null) {
                    cb.onPicked(documentId, document);
                }
            }
        };
        dialogView.setColgramAllowNonPremium(true);
        dialogView.useAccentForPlus = true;
        winRef[0] = activeEmojiPopup = new SelectAnimatedEmojiDialog.SelectAnimatedEmojiDialogWindow(
                dialogView, LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT) {
            @Override
            public void dismiss() {
                super.dismiss();
                if (activeEmojiPopup == this) {
                    activeEmojiPopup = null;
                }
            }
        };
        View safeAnchor = anchor != null && anchor.getWindowToken() != null ? anchor : fragmentView;
        if (safeAnchor != null && safeAnchor.getWindowToken() != null) {
            winRef[0].showAtLocation(safeAnchor, Gravity.CENTER, 0, 0);
            winRef[0].dimBehind();
        }
    }

    // -------------------------------------------------------------------------
    // Small UI Helpers
    // -------------------------------------------------------------------------

    private static TextView makeSectionLabel(Context ctx, ColgramAeroStyler.Palette pal, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setTextColor(pal.textSecondary);
        return tv;
    }

    private static TextView makeToggleChip(Context ctx, ColgramAeroStyler.Palette pal, String text, boolean active) {
        TextView tv = new TextView(ctx);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setSingleLine(true);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(11), dp(7), dp(11), dp(7));
        styleToggleChip(tv, pal, text, active);
        return tv;
    }

    private static void styleToggleChip(TextView tv, ColgramAeroStyler.Palette pal, String text, boolean active) {
        tv.setText(text);
        int fill = active ? ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x36 : 0x20) : pal.cardSurface;
        int stroke = active ? ColgramUiKit.withAlpha(pal.accentPrimary, 0x80) : pal.borderSubtle;
        tv.setTextColor(active ? pal.accentPrimary : pal.textSecondary);
        tv.setBackground(ColgramUiKit.makeRoundedBg(fill, 999f, stroke, 1f));
    }

    private LinearLayout makeModelChipCard(Context ctx, ColgramAeroStyler.Palette pal, boolean selected,
                                           TLRPC.Document doc, String offlineRawKey, String label) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(6), dp(8), dp(6), dp(6));
        int fill = selected ? ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x30 : 0x1A) : pal.cardSurface;
        int stroke = selected ? pal.accentPrimary : pal.borderSubtle;
        card.setBackground(ColgramUiKit.makeRoundedBg(fill, 12f, stroke, selected ? 1.5f : 1f));

        BackupImageView img = new BackupImageView(ctx);
        img.setAspectFit(true);
        if (doc != null) {
            bindDocumentToBackupImageView(img, doc, 40);
        } else {
            img.setImageDrawable(ColgramLocalProfileHelper.createOfflineGiftDrawable(offlineRawKey, dp(40)));
        }
        card.addView(img, LayoutHelper.createLinear(40, 40, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 4));

        TextView tv = new TextView(ctx);
        tv.setText(TextUtils.isEmpty(label) ? "Подарок" : label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
        tv.setTextColor(selected ? pal.accentPrimary : pal.textPrimary);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER);
        card.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return card;
    }

    private static LinearLayout makeBackdropSwatch(Context ctx, ColgramAeroStyler.Palette pal,
                                                   int centerRgb, int edgeRgb, String label, boolean selected) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER_HORIZONTAL);
        wrap.setPadding(dp(4), dp(5), dp(4), dp(5));
        if (selected) {
            wrap.setBackground(ColgramUiKit.makeRoundedBg(
                    ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x28 : 0x16), 10f, pal.accentPrimary, 1.5f));
        }

        View circle = new View(ctx);
        GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF000000 | centerRgb, 0xFF000000 | edgeRgb});
        gd.setShape(GradientDrawable.OVAL);
        gd.setStroke(dp(1.5f), selected ? pal.accentPrimary : 0x44FFFFFF);
        circle.setBackground(gd);
        wrap.addView(circle, LayoutHelper.createLinear(34, 34, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 4));

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f);
        tv.setTextColor(selected ? pal.accentPrimary : pal.textSecondary);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER);
        wrap.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return wrap;
    }

    private static void bindDocumentToBackupImageView(BackupImageView view, TLRPC.Document doc, int sizeDp) {
        if (view == null || doc == null) return;
        TLRPC.PhotoSize thumb = FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, dp(sizeDp));
        SvgHelper.SvgDrawable svgThumb = DocumentObject.getSvgThumb(doc, Theme.key_windowBackgroundGray, 0.3f);
        String filter = sizeDp + "_" + sizeDp + "_nolimit_pcache";
        view.setImage(
                ImageLocation.getForDocument(doc), filter,
                ImageLocation.getForDocument(thumb, doc), filter,
                svgThumb, doc
        );
    }

    private static String formatRarityLabel(LocalGiftSpec g) {
        if (g == null) return "1.5%";
        if (ColgramLocalProfileStore.RARITY_UNCOMMON.equals(g.rarityKind)) return "Uncommon";
        if (ColgramLocalProfileStore.RARITY_RARE.equals(g.rarityKind)) return "Rare";
        if (ColgramLocalProfileStore.RARITY_EPIC.equals(g.rarityKind)) return "Epic";
        if (ColgramLocalProfileStore.RARITY_LEGENDARY.equals(g.rarityKind)) return "Legendary";
        float pct = g.rarityPermille / 10f;
        return String.format(Locale.US, "%.1f%%", pct);
    }

    private static int parseIntClamped(CharSequence cs, int def, int min, int max) {
        if (cs == null) return def;
        try {
            int v = Integer.parseInt(cs.toString().trim());
            return Math.max(min, Math.min(max, v));
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static long parseLongClamped(CharSequence cs, long def, long min, long max) {
        if (cs == null) return def;
        try {
            long v = Long.parseLong(cs.toString().trim());
            return Math.max(min, Math.min(max, v));
        } catch (Throwable ignored) {
            return def;
        }
    }

    // -------------------------------------------------------------------------
    // Live Profile Header Preview Cell
    // -------------------------------------------------------------------------

    private final class LiveProfilePreviewCell extends FrameLayout {
        private final LinearLayout card;
        private final TextView localPill;
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable;
        private final LinearLayout nameRow;
        private final BackupImageView leftCustomBadgeView;
        private final TextView nameView;
        private final ImageView officialVerifiedView;
        private final BackupImageView rightStatusEmojiView;
        private final ImageView rightPremiumStarView;
        private final TextView ratingPill;
        private final TextView bioPreview;
        private final LinearLayout pinnedGiftsStrip;

        LiveProfilePreviewCell(Context context) {
            super(context);
            setPadding(dp(12), dp(10), dp(12), dp(6));

            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(16), dp(14), dp(16), dp(14));
            addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            localPill = ColgramUiKit.makePillChip(context, "Локально · видите только вы", 0x33000000, 0xFFFFFFFF, 0x44FFFFFF);
            card.addView(localPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 12));

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(34));
            avatarDrawable = new AvatarDrawable();
            card.addView(avatarView, LayoutHelper.createLinear(68, 68, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 10));

            nameRow = new LinearLayout(context);
            nameRow.setOrientation(LinearLayout.HORIZONTAL);
            nameRow.setGravity(Gravity.CENTER);
            card.addView(nameRow, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 4));

            leftCustomBadgeView = new BackupImageView(context);
            leftCustomBadgeView.setAspectFit(true);
            leftCustomBadgeView.setVisibility(GONE);
            nameRow.addView(leftCustomBadgeView, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 0, 0, 5, 0));

            nameView = new TextView(context);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
            nameView.setTypeface(AndroidUtilities.bold());
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameRow.addView(nameView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

            officialVerifiedView = new ImageView(context);
            officialVerifiedView.setImageResource(R.drawable.verified_area);
            officialVerifiedView.setVisibility(GONE);
            nameRow.addView(officialVerifiedView, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 5, 0, 0, 0));

            rightStatusEmojiView = new BackupImageView(context);
            rightStatusEmojiView.setAspectFit(true);
            rightStatusEmojiView.setVisibility(GONE);
            nameRow.addView(rightStatusEmojiView, LayoutHelper.createLinear(20, 20, Gravity.CENTER_VERTICAL, 5, 0, 0, 0));

            rightPremiumStarView = new ImageView(context);
            rightPremiumStarView.setImageResource(R.drawable.msg_premium_liststar);
            rightPremiumStarView.setVisibility(GONE);
            nameRow.addView(rightPremiumStarView, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 5, 0, 0, 0));

            ratingPill = ColgramUiKit.makePillChip(context, "", 0x33FFFFFF, 0xFFFFFFFF, 0x44FFFFFF);
            ratingPill.setVisibility(GONE);
            card.addView(ratingPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 2, 0, 4));

            bioPreview = new TextView(context);
            bioPreview.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            bioPreview.setGravity(Gravity.CENTER);
            bioPreview.setMaxLines(2);
            bioPreview.setEllipsize(TextUtils.TruncateAt.END);
            bioPreview.setVisibility(GONE);
            card.addView(bioPreview, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 8, 2, 8, 4));

            pinnedGiftsStrip = new LinearLayout(context);
            pinnedGiftsStrip.setOrientation(LinearLayout.HORIZONTAL);
            pinnedGiftsStrip.setGravity(Gravity.CENTER);
            card.addView(pinnedGiftsStrip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 8, 0, 0));
        }

        void bind() {
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            boolean enabled = ColgramLocalProfileStore.isEnabled(currentAccount);
            CosmeticsSpec cos = ColgramLocalProfileStore.getCosmetics(currentAccount);
            long selfId = UserConfig.getInstance(currentAccount).getClientUserId();
            TLRPC.User selfUser = MessagesController.getInstance(currentAccount).getUser(selfId);
            if (selfUser == null) {
                selfUser = UserConfig.getInstance(currentAccount).getCurrentUser();
            }

            // Resolve backdrop gradient
            int cTop = pal.cardElevated;
            int cBottom = pal.cardSurface;
            if (enabled) {
                MessagesController.PeerColor pc = ColgramLocalProfileHelper.getLocalProfilePeerColor(currentAccount, selfId);
                if (pc != null) {
                    cTop = pc.getBgColor1(pal.dark);
                    cBottom = pc.getBgColor2(pal.dark);
                }
            }
            GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{cTop, cBottom});
            bg.setCornerRadius(dp(18));
            bg.setStroke(dp(1), pal.borderSubtle);
            card.setBackground(bg);

            int ink = ColgramThemePolicy.contrastInkOn(cTop);
            int subInk = ColgramUiKit.withAlpha(ink, 0xCC);
            localPill.setText(enabled ? "Локально · видите только вы" : "Выключено · предпросмотр неактивен");
            localPill.setTextColor(ink);
            localPill.setBackground(ColgramUiKit.makeRoundedBg(
                    ColgramUiKit.withAlpha(ink, 0x22), 999f, ColgramUiKit.withAlpha(ink, 0x44), 1f));

            if (selfUser != null) {
                avatarDrawable.setInfo(currentAccount, selfUser);
                avatarView.setForUserOrChat(selfUser, avatarDrawable);
                nameView.setText(UserObject.getUserName(selfUser));
            } else {
                nameView.setText("Ваш профиль");
            }
            nameView.setTextColor(ink);

            // Badges
            boolean showCustomLeft = enabled && ColgramLocalProfileStore.VERIFIED_CUSTOM.equals(cos.verifiedMode) && cos.customBadgeDocId != 0L;
            leftCustomBadgeView.setVisibility(showCustomLeft ? VISIBLE : GONE);
            if (showCustomLeft) {
                leftCustomBadgeView.setAnimatedEmojiDrawable(AnimatedEmojiDrawable.make(
                        currentAccount, AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES, cos.customBadgeDocId));
            }

            boolean showOfficial = enabled && ColgramLocalProfileStore.VERIFIED_OFFICIAL.equals(cos.verifiedMode);
            officialVerifiedView.setVisibility(showOfficial ? VISIBLE : GONE);
            officialVerifiedView.setColorFilter(ink, PorterDuff.Mode.SRC_IN);

            long statusDocId = enabled ? ColgramLocalProfileHelper.getLocalEmojiStatusDocumentId(currentAccount, selfId) : 0L;
            if (statusDocId != 0L) {
                rightStatusEmojiView.setVisibility(VISIBLE);
                rightStatusEmojiView.setAnimatedEmojiDrawable(AnimatedEmojiDrawable.make(
                        currentAccount, AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES, statusDocId));
                rightPremiumStarView.setVisibility(GONE);
            } else if (enabled && cos.premiumBadge) {
                rightStatusEmojiView.setVisibility(GONE);
                rightPremiumStarView.setVisibility(VISIBLE);
                rightPremiumStarView.setColorFilter(ink, PorterDuff.Mode.SRC_IN);
            } else {
                rightStatusEmojiView.setVisibility(GONE);
                rightPremiumStarView.setVisibility(GONE);
            }

            if (enabled && cos.starRatingEnabled) {
                ratingPill.setVisibility(VISIBLE);
                ratingPill.setText("★ Уровень " + cos.starRatingLevel + " · " + cos.starRatingStars);
                ratingPill.setTextColor(ink);
                ratingPill.setBackground(ColgramUiKit.makeRoundedBg(
                        ColgramUiKit.withAlpha(ink, 0x1E), 999f, ColgramUiKit.withAlpha(ink, 0x3A), 1f));
            } else {
                ratingPill.setVisibility(GONE);
            }

            if (enabled && !TextUtils.isEmpty(cos.bioOverride)) {
                bioPreview.setVisibility(VISIBLE);
                bioPreview.setText(cos.bioOverride);
                bioPreview.setTextColor(subInk);
            } else {
                bioPreview.setVisibility(GONE);
            }

            // Floating pinned gifts preview
            pinnedGiftsStrip.removeAllViews();
            List<LocalGiftSpec> pinned = ColgramLocalProfileStore.getPinnedGifts(currentAccount);
            if (enabled && !pinned.isEmpty()) {
                pinnedGiftsStrip.setVisibility(VISIBLE);
                int showCount = Math.min(pinned.size(), 6);
                for (int i = 0; i < showCount; i++) {
                    LocalGiftSpec g = pinned.get(i);
                    FrameLayout orb = new FrameLayout(getContext());
                    GradientDrawable orbBg = new GradientDrawable(
                            GradientDrawable.Orientation.TL_BR,
                            new int[]{0xFF000000 | g.centerRgb, 0xFF000000 | g.edgeRgb});
                    orbBg.setShape(GradientDrawable.OVAL);
                    orbBg.setStroke(dp(1), 0x66FFFFFF);
                    orb.setBackground(orbBg);

                    BackupImageView icon = new BackupImageView(getContext());
                    icon.setAspectFit(true);
                    TLRPC.Document doc = ColgramLocalProfileHelper.resolveGiftDocument(currentAccount, g);
                    if (doc != null) {
                        bindDocumentToBackupImageView(icon, doc, 22);
                    } else {
                        icon.setImageDrawable(ColgramLocalProfileHelper.createOfflineGiftDrawable(g.fallbackRawKey, dp(22)));
                    }
                    orb.addView(icon, LayoutHelper.createFrame(22, 22, Gravity.CENTER));
                    if (ColgramMenuChrome.canRunRichMotion(getContext())) {
                        orb.setScaleX(0.92f);
                        orb.setScaleY(0.92f);
                        orb.animate().scaleX(1f).scaleY(1f).setDuration(200L).setStartDelay(i * 25L).start();
                    }
                    pinnedGiftsStrip.addView(orb, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 3, 0, 3, 0));
                }
                if (pinned.size() > 6) {
                    TextView more = ColgramUiKit.makePillChip(getContext(), "+" + (pinned.size() - 6),
                            ColgramUiKit.withAlpha(ink, 0x22), ink, 0);
                    pinnedGiftsStrip.addView(more, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 4, 0, 0, 0));
                }
            } else {
                pinnedGiftsStrip.setVisibility(GONE);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Local Gift Row Cell (Pin, Up, Down, Delete + Tap to Edit)
    // -------------------------------------------------------------------------

    private final class LocalGiftRowCell extends LinearLayout {
        private final FrameLayout iconWrap;
        private final BackupImageView iconView;
        private final TextView titleView;
        private final TextView subtitleView;
        private final ImageView pinBtn;
        private final ImageView upBtn;
        private final ImageView downBtn;
        private final ImageView delBtn;

        LocalGiftRowCell(Context context) {
            super(context);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(14), dp(10), dp(10), dp(10));

            iconWrap = new FrameLayout(context);
            addView(iconWrap, LayoutHelper.createLinear(44, 44, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

            iconView = new BackupImageView(context);
            iconView.setAspectFit(true);
            iconWrap.addView(iconView, LayoutHelper.createFrame(32, 32, Gravity.CENTER));

            LinearLayout texts = new LinearLayout(context);
            texts.setOrientation(VERTICAL);
            addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            subtitleView = new TextView(context);
            subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            subtitleView.setSingleLine(true);
            subtitleView.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            pinBtn = makeActionIcon(context, R.drawable.msg_pin);
            upBtn = makeActionIcon(context, R.drawable.msg_go_up);
            downBtn = makeActionIcon(context, R.drawable.msg_go_down);
            delBtn = makeActionIcon(context, R.drawable.msg_delete);

            addView(pinBtn, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL, 2, 0, 2, 0));
            addView(upBtn, LayoutHelper.createLinear(30, 32, Gravity.CENTER_VERTICAL, 1, 0, 1, 0));
            addView(downBtn, LayoutHelper.createLinear(30, 32, Gravity.CENTER_VERTICAL, 1, 0, 1, 0));
            addView(delBtn, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL, 2, 0, 0, 0));
        }

        private ImageView makeActionIcon(Context ctx, int res) {
            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iv.setPadding(dp(6), dp(6), dp(6), dp(6));
            iv.setImageResource(res);
            return iv;
        }

        void bind(final LocalGiftSpec spec, int index, int total) {
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

            GradientDrawable bg = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[]{0xFF000000 | spec.centerRgb, 0xFF000000 | spec.edgeRgb});
            bg.setCornerRadius(dp(11));
            iconWrap.setBackground(bg);

            TLRPC.Document doc = ColgramLocalProfileHelper.resolveGiftDocument(currentAccount, spec);
            if (doc != null) {
                bindDocumentToBackupImageView(iconView, doc, 32);
            } else {
                iconView.setImageDrawable(ColgramLocalProfileHelper.createOfflineGiftDrawable(spec.fallbackRawKey, dp(32)));
            }

            titleView.setTextColor(pal.textPrimary);
            subtitleView.setTextColor(pal.textSecondary);
            String t = TextUtils.isEmpty(spec.title) ? "Подарок" : spec.title;
            titleView.setText(spec.isUnique ? (t + " #" + spec.num) : t);
            String sub = (spec.pinnedToTop ? "Закреплён · " : "") + spec.backdropName + " · " + formatRarityLabel(spec);
            subtitleView.setText(sub);

            pinBtn.setImageResource(spec.pinnedToTop ? R.drawable.msg_unpin : R.drawable.msg_pin);
            pinBtn.setColorFilter(spec.pinnedToTop ? pal.accentPrimary : pal.textSecondary, PorterDuff.Mode.SRC_IN);
            pinBtn.setOnClickListener(v -> {
                ColgramLocalProfileStore.togglePin(currentAccount, spec.localId);
                applyAndRefresh();
            });

            boolean canUp = index > 0;
            boolean canDown = index < total - 1;
            upBtn.setAlpha(canUp ? 1f : 0.32f);
            upBtn.setColorFilter(pal.textSecondary, PorterDuff.Mode.SRC_IN);
            upBtn.setOnClickListener(v -> {
                if (canUp && ColgramLocalProfileStore.moveGift(currentAccount, spec.localId, -1)) {
                    applyAndRefresh();
                }
            });

            downBtn.setAlpha(canDown ? 1f : 0.32f);
            downBtn.setColorFilter(pal.textSecondary, PorterDuff.Mode.SRC_IN);
            downBtn.setOnClickListener(v -> {
                if (canDown && ColgramLocalProfileStore.moveGift(currentAccount, spec.localId, +1)) {
                    applyAndRefresh();
                }
            });

            delBtn.setColorFilter(pal.semanticCrimson, PorterDuff.Mode.SRC_IN);
            delBtn.setOnClickListener(v -> {
                Activity act = getParentActivity();
                if (act == null || act.isFinishing()) return;
                ColgramUiKit.showConfirmSheet(act, getResourceProvider(), R.drawable.msg_delete,
                        "Удалить локальный подарок?",
                        "Удалить «" + t + "» из вашего локального профиля?",
                        "Удалить", true,
                        () -> {
                            ColgramLocalProfileStore.removeGift(currentAccount, spec.localId);
                            applyAndRefresh();
                        }, "Отмена", null);
            });
        }
    }

    // -------------------------------------------------------------------------
    // RecyclerView Adapter
    // -------------------------------------------------------------------------

    private final class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        ListAdapter(Context context) {
            this.mContext = context;
        }

        @Override
        public int getItemCount() {
            return rowCount;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int type = holder.getItemViewType();
            return type == VIEW_TYPE_CHECK || type == VIEW_TYPE_DETAIL || type == VIEW_TYPE_GIFT_ROW;
        }

        @Override
        public int getItemViewType(int position) {
            if (position == previewRow) return VIEW_TYPE_PREVIEW;
            if (position == sectionControlRow || position == sectionGiftsRow
                    || position == sectionCosmeticsRow || position == sectionBackupRow) return VIEW_TYPE_HEADER;
            if (position == masterToggleRow || position == menuShortcutRow || position == premiumBadgeRow) return VIEW_TYPE_CHECK;
            if (giftsStartRow >= 0 && position >= giftsStartRow && position < giftsEndRow) return VIEW_TYPE_GIFT_ROW;
            if (position == emptyGiftsInfoRow || position == infoRow) return VIEW_TYPE_INFO;
            if (position == footerShadowRow) return VIEW_TYPE_SHADOW;
            return VIEW_TYPE_DETAIL;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            switch (viewType) {
                case VIEW_TYPE_PREVIEW:
                    view = new LiveProfilePreviewCell(mContext);
                    break;
                case VIEW_TYPE_HEADER:
                    view = new HeaderCell(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;
                case VIEW_TYPE_CHECK:
                    view = new TextCheckCell(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;
                case VIEW_TYPE_GIFT_ROW:
                    view = new LocalGiftRowCell(mContext);
                    break;
                case VIEW_TYPE_INFO:
                    view = new TextInfoPrivacyCell(mContext);
                    break;
                case VIEW_TYPE_SHADOW:
                    view = new ShadowSectionCell(mContext);
                    break;
                case VIEW_TYPE_DETAIL:
                default:
                    view = new TextDetailSettingsCell(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            int type = holder.getItemViewType();
            CosmeticsSpec cos = ColgramLocalProfileStore.getCosmetics(currentAccount);

            if (type == VIEW_TYPE_PREVIEW) {
                ((LiveProfilePreviewCell) holder.itemView).bind();
            } else if (type == VIEW_TYPE_HEADER) {
                HeaderCell h = (HeaderCell) holder.itemView;
                if (position == sectionControlRow) {
                    h.setText("Режим предпросмотра");
                    ColgramMenuChrome.styleHeader(h, ColgramMenuChrome.COLOR_VIOLET, 0xFFA78BFA);
                } else if (position == sectionGiftsRow) {
                    h.setText("Подарки профиля (безлимитно · " + cachedGifts.size() + ")");
                    ColgramMenuChrome.styleHeader(h, ColgramMenuChrome.COLOR_AMBER, 0xFFFBBF24);
                } else if (position == sectionCosmeticsRow) {
                    h.setText("Значки и оформление профиля");
                    ColgramMenuChrome.styleHeader(h, ColgramMenuChrome.COLOR_BLUE, 0xFF60A5FA);
                } else {
                    h.setText("Резервная копия и сброс");
                    ColgramMenuChrome.styleHeader(h, ColgramMenuChrome.COLOR_SLATE, 0xFF94A3B8);
                }
            } else if (type == VIEW_TYPE_CHECK) {
                TextCheckCell c = (TextCheckCell) holder.itemView;
                c.setColgramWrapTitle(true);
                if (position == masterToggleRow) {
                    ColgramMenuChrome.applyCheckIcon(c, ColgramMenuChrome.COLOR_VIOLET, R.drawable.menu_gift, true);
                    c.setTextAndValueAndCheck(
                            "Включить локальное оформление и подарки",
                            "Локально · видите только вы (по умолчанию выключено)",
                            ColgramLocalProfileStore.isEnabled(currentAccount), true, true);
                } else if (position == menuShortcutRow) {
                    ColgramMenuChrome.applyCheckIcon(c, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_openprofile, true);
                    c.setTextAndValueAndCheck(
                            "Пункт быстрого входа в меню профиля (⋮)",
                            "Добавляет «Оформление и подарки (локально)» в свой профиль",
                            cos.showProfileMenuShortcut, true, true);
                } else if (position == premiumBadgeRow) {
                    ColgramMenuChrome.applyCheckIcon(c, ColgramMenuChrome.COLOR_AMBER, R.drawable.msg_premium_liststar, true);
                    c.setTextAndValueAndCheck(
                            "Локальная звезда Telegram Premium",
                            "Только визуальный значок · не влияет на серверные лимиты",
                            cos.premiumBadge, true, true);
                }
            } else if (type == VIEW_TYPE_GIFT_ROW) {
                int idx = position - giftsStartRow;
                if (idx >= 0 && idx < cachedGifts.size()) {
                    ((LocalGiftRowCell) holder.itemView).bind(cachedGifts.get(idx), idx, cachedGifts.size());
                }
            } else if (type == VIEW_TYPE_DETAIL) {
                TextDetailSettingsCell d = (TextDetailSettingsCell) holder.itemView;
                if (position == openOwnProfileRow) {
                    ColgramMenuChrome.applyDetailIcon(d, "Открыть мой профиль",
                            "Посмотреть шапку, плавающие подарки и вкладку «Подарки»",
                            R.drawable.msg_openprofile, ColgramMenuChrome.COLOR_EMERALD, false);
                } else if (position == addGiftRow) {
                    ColgramMenuChrome.applyDetailIcon(d, "+ Добавить подарок",
                            "Каталог Telegram, коллекционные модели или 12 офлайн-анимаций",
                            R.drawable.msg_add, ColgramMenuChrome.COLOR_AMBER, !cachedGifts.isEmpty());
                } else if (position == verifiedModeRow) {
                    String val;
                    if (ColgramLocalProfileStore.VERIFIED_OFFICIAL.equals(cos.verifiedMode)) {
                        val = "Официальная галочка Telegram";
                    } else if (ColgramLocalProfileStore.VERIFIED_CUSTOM.equals(cos.verifiedMode)) {
                        val = TextUtils.isEmpty(cos.customBadgeText)
                                ? "Свой значок (эмодзи)"
                                : ("Свой значок · " + cos.customBadgeText);
                    } else {
                        val = "Выключено";
                    }
                    ColgramMenuChrome.applyDetailIcon(d, "Галочка и значок верификации", val,
                            R.drawable.verified_area, ColgramMenuChrome.COLOR_BLUE, true);
                } else if (position == emojiStatusRow) {
                    String val;
                    if (cos.emojiStatusCollectibleGiftId > 0L) {
                        LocalGiftSpec g = ColgramLocalProfileStore.getGiftById(currentAccount, cos.emojiStatusCollectibleGiftId);
                        val = g != null ? ("Надет подарок: " + g.title + " #" + g.num) : "Локальный коллекционный статус";
                    } else if (cos.emojiStatusDocId != 0L) {
                        val = "Выбран кастомный эмодзи (#" + cos.emojiStatusDocId + ")";
                    } else {
                        val = "Не выбран";
                    }
                    ColgramMenuChrome.applyDetailIcon(d, "Локальный эмодзи-статус", val,
                            R.drawable.menu_feature_status, ColgramMenuChrome.COLOR_CYAN, true);
                } else if (position == profileColorRow) {
                    String val;
                    if (cos.profileColorId == ColgramLocalProfileStore.PROFILE_COLOR_CUSTOM) {
                        val = "Свой HEX: " + ColgramLocalProfileStore.formatHexRgb(cos.profileCustomCenterRgb)
                                + " → " + ColgramLocalProfileStore.formatHexRgb(cos.profileCustomEdgeRgb);
                    } else if (cos.profileColorId >= 0) {
                        String n = cos.profileColorId < PEER_COLOR_NAMES.length ? PEER_COLOR_NAMES[cos.profileColorId] : ("#" + cos.profileColorId);
                        val = "Палитра Telegram: " + n;
                    } else {
                        val = "По умолчанию";
                    }
                    ColgramMenuChrome.applyDetailIcon(d, "Цвет фона шапки профиля", val,
                            R.drawable.menu_profile_colors, ColgramMenuChrome.COLOR_VIOLET, true);
                } else if (position == profilePatternRow) {
                    ColgramMenuChrome.applyDetailIcon(d, "Узор фона шапки профиля",
                            cos.profilePatternDocId != 0L ? ("Установлен (#" + cos.profilePatternDocId + ")") : "Не выбран",
                            R.drawable.msg_emoji_smiles, ColgramMenuChrome.COLOR_ROSE, true);
                } else if (position == accentColorRow) {
                    String val = cos.accentColorId >= 0
                            ? (cos.accentColorId < PEER_COLOR_NAMES.length ? PEER_COLOR_NAMES[cos.accentColorId] : ("Палитра #" + cos.accentColorId))
                            : "По умолчанию";
                    ColgramMenuChrome.applyDetailIcon(d, "Цвет имени и ответов (Акцент)", val,
                            R.drawable.msg_colors, ColgramMenuChrome.COLOR_TEAL, true);
                } else if (position == accentPatternRow) {
                    ColgramMenuChrome.applyDetailIcon(d, "Узор цитат и ответов",
                            cos.accentPatternDocId != 0L ? ("Установлен (#" + cos.accentPatternDocId + ")") : "Не выбран",
                            R.drawable.msg_customize, ColgramMenuChrome.COLOR_INDIGO, true);
                } else if (position == starRatingRow) {
                    String val = cos.starRatingEnabled
                            ? ("Уровень " + cos.starRatingLevel + " · " + cos.starRatingStars + " ★")
                            : "Выключено";
                    ColgramMenuChrome.applyDetailIcon(d, "Локальный рейтинг звёзд", val,
                            R.drawable.filled_rating_crown, ColgramMenuChrome.COLOR_AMBER, true);
                } else if (position == bioOverrideRow) {
                    ColgramMenuChrome.applyDetailIcon(d, "Локальное «О себе» (Bio)",
                            TextUtils.isEmpty(cos.bioOverride) ? "Не задано (используется реальное)" : cos.bioOverride,
                            R.drawable.msg_edit, ColgramMenuChrome.COLOR_EMERALD, false);
                } else if (position == exportJsonRow) {
                    ColgramMenuChrome.applyDetailIcon(d, "Экспортировать профиль (JSON)",
                            "Скопировать все локальные подарки и оформление в буфер",
                            R.drawable.msg_share, ColgramMenuChrome.COLOR_EMERALD, true);
                } else if (position == importJsonRow) {
                    ColgramMenuChrome.applyDetailIcon(d, "Импортировать профиль (JSON)",
                            "Восстановить локальные подарки и оформление из текста",
                            R.drawable.msg_download, ColgramMenuChrome.COLOR_BLUE, true);
                } else if (position == resetAccountRow) {
                    ColgramMenuChrome.applyDetailIcon(d, "Сбросить всё для этого аккаунта",
                            "Удалить все локальные подарки, значки и цвета",
                            R.drawable.msg_clear, ColgramMenuChrome.COLOR_CRIMSON, false);
                }
            } else if (type == VIEW_TYPE_INFO) {
                TextInfoPrivacyCell cell = (TextInfoPrivacyCell) holder.itemView;
                if (position == emptyGiftsInfoRow) {
                    cell.setText("Подарков пока нет. Нажмите «+ Добавить подарок», чтобы собрать коллекцию в шапке и вкладке «Подарки». Удерживайте подарок в списке для предпросмотра карточки.");
                } else {
                    cell.setText("Все подарки, значки, статусы и цвета этой студии работают исключительно локально (видите только вы). "
                            + "Никакие запросы на сервер Telegram не отправляются, а при выключении переключателя профиль мгновенно возвращается к оригинальному виду.");
                }
            }
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> list = new ArrayList<>();
        list.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_windowBackgroundGray));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_SELECTOR, null, null, null, null, Theme.key_listSelector));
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
        // LAST delegate: applies Colgram ActionBar + surface theme cleanly without conflicting stock entries
        list.add(new ThemeDescription(listView, 0,
                new Class[]{LiveProfilePreviewCell.class, LocalGiftRowCell.class}, null, null, () -> {
            ColgramMenuChrome.styleActionBar(actionBar);
            if (fragmentView != null) {
                fragmentView.setBackgroundColor(ColgramAeroStyler.Palette.resolve().sheetBgBottom);
            }
            if (listView != null && adapter != null) {
                listView.invalidate();
                adapter.notifyDataSetChanged();
            }
        }, Theme.key_windowBackgroundWhite));
        return list;
    }

    private static int dp(float value) {
        return AndroidUtilities.dp(value);
    }
}

package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;

import org.colgram.core.ColgramAccountManager;
import org.colgram.core.ColgramAccountVaultPolicy;
import org.colgram.core.ColgramBackupCodec;
import org.colgram.core.ColgramPersistentBackup;
import org.colgram.core.ColgramThemePolicy;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Shared UI helpers for Colgram's unlimited account switcher, encrypted account vault,
 * unlimited account pinning, and Human/Bot pill badges.
 */
public final class ColgramAccountSwitcherHelper {

    private ColgramAccountSwitcherHelper() {}

    private static int dp(float value) {
        return AndroidUtilities.dp(value);
    }

    /** Builds a styled switcher row with avatar, name, Human/Bot pill badge, and pin toggle. */
    public static LinearLayout buildAccountRow(Context context, int account, boolean selected, Runnable onChanged) {
        return buildAccountRow(context, null, account, selected, onChanged);
    }

    public static LinearLayout buildAccountRow(Context context, Theme.ResourcesProvider rp, int account, boolean selected, Runnable onChanged) {
        final LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), 0, 0));

        final TLRPC.User user = UserConfig.getInstance(account).getCurrentUser();
        final long userId = user != null ? user.id : UserConfig.getInstance(account).getClientUserId();
        final boolean isBot = user != null && user.bot;

        final AvatarDrawable avatarDrawable = new AvatarDrawable();
        avatarDrawable.setInfo(account, user);

        final FrameLayout avatarContainer = new FrameLayout(context) {
            private final Paint selectedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

            @Override
            protected void dispatchDraw(@NonNull Canvas canvas) {
                if (selected) {
                    selectedPaint.setStyle(Paint.Style.STROKE);
                    selectedPaint.setStrokeWidth(dp(1.5f));
                    selectedPaint.setColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
                    canvas.drawCircle(getWidth() / 2.0f, getHeight() / 2.0f, dp(16), selectedPaint);
                }
                super.dispatchDraw(canvas);
            }
        };
        row.addView(avatarContainer, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 10, 0, 0, 0));

        final BackupImageView avatarView = new BackupImageView(context);
        if (selected) {
            avatarView.setScaleX(0.833f);
            avatarView.setScaleY(0.833f);
        }
        avatarView.setRoundRadius(dp(16));
        avatarView.getImageReceiver().setCurrentAccount(account);
        avatarView.setForUserOrChat(user, avatarDrawable);
        avatarContainer.addView(avatarView, LayoutHelper.createFrame(32, 32, Gravity.CENTER));

        final int bgSurface = Theme.getColor(Theme.key_dialogBackground, rp);
        final int textColor = ColgramThemePolicy.ensureReadableOnSurface(
                Theme.getColor(Theme.key_dialogTextBlack, rp), bgSurface, 0xffffffff, 0xff16181e, 4.5);

        final TextView nameView = new TextView(context);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        nameView.setTypeface(AndroidUtilities.bold());
        nameView.setTextColor(textColor);
        String displayName = UserObject.getUserName(user);
        nameView.setText(TextUtils.isEmpty(displayName) ? ("Аккаунт " + (account + 1)) : displayName);
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(nameView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 10, 0, 4, 0));

        final TextView badgePill = buildRoleBadge(context, rp, isBot);
        row.addView(badgePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 20, Gravity.CENTER_VERTICAL, 2, 0, 4, 0));

        final boolean[] isPinned = new boolean[] { ColgramAccountManager.isAccountPinned(context, userId, account) };
        final ImageView pinBtn = new ImageView(context);
        pinBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        pinBtn.setPadding(dp(4), dp(4), dp(4), dp(4));
        pinBtn.setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), dp(14), dp(14)));
        applyPinIconStyle(pinBtn, rp, isPinned[0], bgSurface);
        pinBtn.setOnClickListener(v -> {
            isPinned[0] = ColgramAccountManager.toggleAccountPin(context, userId, account);
            applyPinIconStyle(pinBtn, rp, isPinned[0], bgSurface);
            pinBtn.animate().scaleX(1.22f).scaleY(1.22f).setDuration(90)
                    .withEndAction(() -> pinBtn.animate().scaleX(1f).scaleY(1f).setDuration(90).start())
                    .start();
            if (onChanged != null) {
                AndroidUtilities.runOnUIThread(onChanged, 185L);
            }
        });
        row.addView(pinBtn, LayoutHelper.createLinear(28, 28, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

        return row;
    }

    private static TextView buildRoleBadge(Context context, Theme.ResourcesProvider rp, boolean isBot) {
        TextView badge = new TextView(context);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int fill = isBot ? (accent != 0 ? accent : 0xff1e78d6) : 0xff1e9e6a;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(9));
        badge.setBackground(bg);
        badge.setPadding(dp(6), dp(1), dp(6), dp(1));
        badge.setGravity(Gravity.CENTER);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
        badge.setTypeface(AndroidUtilities.bold());
        badge.setTextColor(ColgramThemePolicy.contrastInkOn(fill));
        badge.setText(ColgramAccountVaultPolicy.pillText(isBot));
        return badge;
    }

    private static void applyPinIconStyle(ImageView view, Theme.ResourcesProvider rp, boolean pinned, int surfaceColor) {
        view.setImageResource(pinned ? R.drawable.msg_pin_filled : R.drawable.msg_pin);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        int tint = pinned ? (accent != 0 ? accent : 0xffffb733) : Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon, rp);
        tint = ColgramThemePolicy.ensureReadableOnSurface(tint, surfaceColor, 0xffd0d6e0, 0xff5a6370, 2.2);
        view.setColorFilter(tint, PorterDuff.Mode.SRC_IN);
        view.setAlpha(pinned ? 1.0f : 0.72f);
    }

    /** Sorts active slot indices with unlimited pinned accounts first, then login order. */
    public static ArrayList<Integer> sortActiveSlots(Context context, List<Integer> slots) {
        long[] userIds = new long[UserConfig.MAX_ACCOUNT_COUNT];
        long[] loginTimes = new long[UserConfig.MAX_ACCOUNT_COUNT];
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig cfg = UserConfig.getInstance(a);
            TLRPC.User u = cfg.getCurrentUser();
            userIds[a] = u != null ? u.id : cfg.getClientUserId();
            loginTimes[a] = cfg.loginTime;
        }
        return new ArrayList<>(ColgramAccountManager.sortActiveAccounts(context, slots, userIds, loginTimes));
    }

    /** Appends "+ Добавить аккаунт" (auto-vaulting past 5) and "Сейф аккаунтов" onto ItemOptions. */
    public static void addUnlimitedAccountActions(BaseFragment fragment, ItemOptions o, int currentAccount) {
        if (fragment == null || o == null || fragment.getContext() == null) return;
        final Context ctx = fragment.getContext();
        int activeCount = UserConfig.getActivatedAccountsCount();
        int vaultCount = countArchivedOnly(ctx);

        o.add(R.drawable.msg_addbot, LocaleController.getString(R.string.AddAccount), () -> {
            o.dismiss();
            openAddAccount(fragment, currentAccount);
        });

        String vaultTitle = "\u0421\u0435\u0439\u0444 \u0430\u043A\u043A\u0430\u0443\u043D\u0442\u043E\u0432 (" + (activeCount + vaultCount) + ")";
        o.add(R.drawable.msg_secret, vaultTitle, () -> {
            o.dismiss();
            showAccountVaultSheet(fragment, currentAccount);
        });
        o.add(R.drawable.msg_archive, "Экспорт / импорт аккаунтов", () -> {
            o.dismiss();
            showAccountExportImportSheet(fragment);
        });
    }

    /** Always opens LoginActivity for a new account, encrypting & archiving LRU slot when 5 slots are full. */
    public static void openAddAccount(BaseFragment fragment, int currentAccount) {
        if (fragment == null || fragment.isFinishing() || fragment.getContext() == null) return;
        BaseFragment navHost = fragment.getParentLayout() != null ? fragment : LaunchActivity.getSafeLastFragment();
        if (navHost == null || navHost.isFinishing() || navHost.getParentLayout() == null) return;
        Context ctx = fragment.getContext().getApplicationContext();

        Integer available = findFreeNativeSlot();
        if (available != null) {
            presentLoginPreservingStack(navHost, available);
            return;
        }

        boolean[] pinned = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
        long[] lastUsed = new long[UserConfig.MAX_ACCOUNT_COUNT];
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig cfg = UserConfig.getInstance(a);
            cfg.loadConfig();
            TLRPC.User u = cfg.getCurrentUser();
            long uid = u != null ? u.id : cfg.getClientUserId();
            pinned[a] = ColgramAccountManager.isAccountPinned(ctx, uid, a);
            lastUsed[a] = cfg.loginTime;
        }
        int activeAccount = UserConfig.isValidAccount(UserConfig.selectedAccount) ? UserConfig.selectedAccount : currentAccount;
        int evictSlot = ColgramAccountVaultPolicy.pickEvictableSlotAllowPinnedFallback(
                pinned, lastUsed, activeAccount);
        if (evictSlot < 0 || evictSlot == activeAccount || evictSlot == UserConfig.selectedAccount) {
            ColgramUiKit.showNotice(ctx, R.drawable.msg_info, "Нет доступного слота", true);
            return;
        }

        UserConfig evictCfg = UserConfig.getInstance(evictSlot);
        TLRPC.User evictUser = evictCfg.getCurrentUser();
        String evictName = evictUser != null ? UserObject.getUserName(evictUser) : ("Slot " + (evictSlot + 1));

        boolean archived = archiveNativeSlot(ctx, evictSlot);
        if (!archived) {
            ColgramUiKit.showNotice(ctx, R.drawable.msg_info, "Не удалось зашифровать слот перед освобождением", true);
            return;
        }

        // Local-only cleanup so the archived server auth key stays 100% valid in the vault.
        MessagesController.getInstance(evictSlot).performLogout(0);
        ColgramAccountManager.clearBotTokenForSlot(ctx, evictSlot);
        ColgramPostButtonsBridge.clearAllForAccount(evictSlot);

        try {
            BulletinFactory.of(navHost).createSimpleBulletin(
                    R.drawable.msg_secret,
                    "Аккаунт " + evictName + " сохранён в зашифрованный сейф"
            ).show();
        } catch (Throwable ignored) {}

        presentLoginPreservingStack(navHost, evictSlot);
    }

    private static void presentLoginPreservingStack(BaseFragment navHost, int slot) {
        if (navHost == null || navHost.isFinishing() || navHost.getParentLayout() == null) return;
        // Preserve MainTabsActivity on the back stack (removeLast=false) so Back returns without restart.
        if (!navHost.presentFragment(new LoginActivity(slot), false)) {
            AndroidUtilities.runOnUIThread(() -> {
                if (!navHost.isFinishing() && navHost.getParentLayout() != null) {
                    navHost.presentFragment(new LoginActivity(slot), false);
                }
            }, 180L);
        }
    }

    public static boolean archiveNativeSlot(Context context, int slot) {
        if (context == null || slot < 0 || slot >= UserConfig.MAX_ACCOUNT_COUNT) return false;
        UserConfig cfg = UserConfig.getInstance(slot);
        if (!cfg.isClientActivated()) return false;
        cfg.saveConfig(false);
        TLRPC.User u = cfg.getCurrentUser();
        long uid = u != null ? u.id : cfg.getClientUserId();
        String name = u != null ? UserObject.getUserName(u) : "";
        String username = u != null && u.username != null ? u.username : "";
        String phone = u != null && u.phone != null ? u.phone : "";
        boolean isBot = u != null && u.bot;
        return ColgramAccountManager.archiveSlot(context, slot, uid, name, username, phone, isBot);
    }

    /** Interactive bottom sheet listing ALL active and vaulted accounts with unlimited pins and 1-tap swap. */
    public static void showAccountVaultSheet(BaseFragment fragment, int currentAccount) {
        if (fragment == null || fragment.isFinishing()) return;
        final Activity activity = fragment.getParentActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context ctx = activity.getApplicationContext();

        ArrayList<Integer> activeSlots = new ArrayList<>();
        HashSet<Long> activeUserIds = new HashSet<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig cfg = UserConfig.getInstance(a);
            cfg.loadConfig();
            if (cfg.isClientActivated()) {
                activeSlots.add(a);
                long uid = cfg.getCurrentUser() != null ? cfg.getCurrentUser().id : cfg.getClientUserId();
                if (uid > 0) activeUserIds.add(uid);
            }
        }
        activeSlots = sortActiveSlots(ctx, activeSlots);

        List<ColgramAccountManager.VaultEntry> allVault = ColgramAccountManager.listVaultedAccounts(ctx);
        List<ColgramAccountManager.VaultEntry> archivedOnly = new ArrayList<>();
        for (ColgramAccountManager.VaultEntry e : allVault) {
            if (e.userId <= 0 || !activeUserIds.contains(e.userId)) {
                archivedOnly.add(e);
            }
        }

        final org.telegram.ui.ActionBar.BottomSheet[] holder = new org.telegram.ui.ActionBar.BottomSheet[1];
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(12), dp(18), dp(18));

        root.addView(ColgramUiKit.makeDragHandle(activity, pal),
                LayoutHelper.createLinear(ColgramUiKit.HANDLE_WIDTH_DP, ColgramUiKit.HANDLE_HEIGHT_DP,
                        Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14));

        root.addView(ColgramUiKit.makeSheetHeader(
                activity, pal, R.drawable.msg_secret, ColgramMenuChrome.COLOR_BLUE,
                "Сейф аккаунтов · без лимита",
                "Быстрое переключение и зашифрованный сейф AES-256",
                (activeSlots.size() + archivedOnly.size()) + " акк.",
                () -> {
                    if (holder[0] != null) holder[0].dismiss();
                }), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final int bgSurface = pal.cardSurface;
        final int titleColor = pal.textPrimary;
        final int subColor = pal.textSecondary;

        TextView header = new TextView(activity);
        header.setText("Активные аккаунты (" + activeSlots.size() + "/5)");
        header.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        header.setTypeface(AndroidUtilities.bold());
        header.setTextColor(pal.accentPrimary);
        header.setPadding(dp(6), dp(4), dp(6), dp(6));
        root.addView(header);

        for (final int slot : activeSlots) {
            LinearLayout row = buildAccountRow(activity, rp, slot, slot == currentAccount, () -> {
                if (holder[0] == null || !holder[0].isShowing()
                        || fragment.isFinishing() || fragment.getParentActivity() == null
                        || activity.isFinishing() || activity.isDestroyed()) return;
                holder[0].dismiss();
                showAccountVaultSheet(fragment, currentAccount);
            });
            row.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                if (slot != currentAccount && LaunchActivity.instance != null) {
                    LaunchActivity.instance.switchToAccount(slot, true);
                }
            });
            row.setMinimumHeight(dp(50));
            root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
        }

        TextView vaultHeader = new TextView(activity);
        vaultHeader.setText("В зашифрованном сейфе AES-256 (" + archivedOnly.size() + ")");
        vaultHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        vaultHeader.setTypeface(AndroidUtilities.bold());
        vaultHeader.setTextColor(pal.accentPrimary);
        vaultHeader.setPadding(dp(6), dp(12), dp(6), dp(6));
        root.addView(vaultHeader);

        if (archivedOnly.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("Когда слотов больше 5 или вы нажмёте «Сохранить в сейф», аккаунты появятся здесь.");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            empty.setTextColor(subColor);
            empty.setPadding(dp(8), dp(4), dp(8), dp(8));
            root.addView(empty);
        } else {
            for (final ColgramAccountManager.VaultEntry entry : archivedOnly) {
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), dp(8), dp(8)));
                row.setPadding(dp(8), dp(6), dp(4), dp(6));

                TLRPC.TL_user vaultAvatarUser = new TLRPC.TL_user();
                vaultAvatarUser.id = entry.userId;
                vaultAvatarUser.first_name = !TextUtils.isEmpty(entry.name) ? entry.name : ("UID " + entry.userId);
                vaultAvatarUser.username = entry.username;
                vaultAvatarUser.bot = entry.isBot;
                AvatarDrawable vaultAvatarDrawable = new AvatarDrawable();
                vaultAvatarDrawable.setInfo(currentAccount, vaultAvatarUser);
                final BackupImageView vaultAvatarView = new BackupImageView(activity);
                vaultAvatarView.setRoundRadius(dp(16));
                vaultAvatarView.setImageDrawable(vaultAvatarDrawable);
                if (entry.userId > 0) {
                    org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                        java.io.File cachedVaultAvatar = org.colgram.core.ColgramBotSync.getCachedBotAvatarFile(currentAccount, entry.userId);
                        if (cachedVaultAvatar != null && cachedVaultAvatar.exists() && cachedVaultAvatar.length() > 64) {
                            final String path = cachedVaultAvatar.getAbsolutePath();
                            AndroidUtilities.runOnUIThread(() -> {
                                if (vaultAvatarView.isAttachedToWindow()) {
                                    vaultAvatarView.setImage(
                                            org.telegram.messenger.ImageLocation.getForPath(path),
                                            "50_50", vaultAvatarDrawable, vaultAvatarUser);
                                }
                            });
                        }
                    });
                }
                row.addView(vaultAvatarView, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

                LinearLayout infoCol = new LinearLayout(activity);
                infoCol.setOrientation(LinearLayout.VERTICAL);

                TextView nameView = new TextView(activity);
                nameView.setText(TextUtils.isEmpty(entry.name) ? ("UID " + entry.userId) : entry.name);
                nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
                nameView.setTypeface(AndroidUtilities.bold());
                nameView.setTextColor(titleColor);
                nameView.setSingleLine(true);
                nameView.setEllipsize(TextUtils.TruncateAt.END);
                infoCol.addView(nameView);

                String meta = !entry.username.isEmpty() ? ("@" + entry.username)
                        : (!entry.phone.isEmpty() ? entry.phone : ("ID " + entry.userId));
                TextView sub = new TextView(activity);
                sub.setText(meta + " · Нажмите для входа");
                sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                sub.setTextColor(subColor);
                sub.setSingleLine(true);
                infoCol.addView(sub);

                row.addView(infoCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                row.addView(buildRoleBadge(activity, rp, entry.isBot),
                        LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 20, Gravity.CENTER_VERTICAL, 4, 0, 4, 0));

                boolean pinned = ColgramAccountManager.isVaultEntryPinned(ctx, entry.vaultKey, entry.userId);
                ImageView pinBtn = new ImageView(activity);
                pinBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                applyPinIconStyle(pinBtn, rp, pinned, bgSurface);
                pinBtn.setOnClickListener(v -> {
                    ColgramAccountManager.toggleVaultEntryPin(ctx, entry.vaultKey, entry.userId);
                    pinBtn.animate().scaleX(1.22f).scaleY(1.22f).setDuration(90)
                            .withEndAction(() -> pinBtn.animate().scaleX(1f).scaleY(1f).setDuration(90)
                                    .withEndAction(() -> {
                                        if (holder[0] == null || !holder[0].isShowing()
                                                || fragment.isFinishing() || activity.isFinishing() || activity.isDestroyed()) return;
                                        holder[0].dismiss();
                                        showAccountVaultSheet(fragment, currentAccount);
                                    }).start())
                            .start();
                });
                row.addView(pinBtn, LayoutHelper.createLinear(28, 28));

                ImageView delBtn = new ImageView(activity);
                delBtn.setImageResource(R.drawable.msg_delete);
                delBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                delBtn.setColorFilter(Theme.getColor(Theme.key_text_RedRegular, rp), PorterDuff.Mode.SRC_IN);
                delBtn.setOnClickListener(v -> {
                    ColgramAccountManager.removeVaultAccount(ctx, entry.vaultKey);
                    if (holder[0] != null) holder[0].dismiss();
                    if (!fragment.isFinishing() && !activity.isFinishing() && !activity.isDestroyed()) {
                        showAccountVaultSheet(fragment, currentAccount);
                    }
                });
                row.addView(delBtn, LayoutHelper.createLinear(28, 28, 2, 0, 0, 0));

                row.setOnClickListener(v -> {
                    if (holder[0] != null) holder[0].dismiss();
                    restoreVaultAccountAndRelaunch(activity, entry);
                });
                root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
        }

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER);
        actions.setPadding(0, dp(14), 0, dp(4));

        TextView saveBtn = new TextView(activity);
        saveBtn.setText("В сейф");
        saveBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        saveBtn.setTypeface(AndroidUtilities.bold());
        saveBtn.setTextColor(pal.textPrimary);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setMinHeight(dp(44));
        saveBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        saveBtn.setMaxLines(2);
        saveBtn.setEllipsize(TextUtils.TruncateAt.END);
        ColgramMenuChrome.attachTactileFeedback(saveBtn, 12, pal.chipSurface, pal.borderSubtle, pal.accentSoft);
        saveBtn.setOnClickListener(v -> {
            saveBtn.setEnabled(false);
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                int saved = 0;
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (archiveNativeSlot(ctx, a)) saved++;
                }
                final int savedCount = saved;
                AndroidUtilities.runOnUIThread(() -> {
                    if (holder[0] != null && holder[0].isShowing()) {
                        holder[0].dismiss();
                        if (!fragment.isFinishing() && !activity.isFinishing() && !activity.isDestroyed()) {
                            showAccountVaultSheet(fragment, currentAccount);
                        }
                    }
                    ColgramUiKit.showNotice(activity != null && !activity.isFinishing() && !activity.isDestroyed() ? activity : ctx,
                            R.drawable.msg_secret, "Зашифровано аккаунтов: " + savedCount, false);
                });
            });
        });
        actions.addView(saveBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

        TextView addBtn = new TextView(activity);
        addBtn.setText("+ Добавить аккаунт");
        addBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        addBtn.setTypeface(AndroidUtilities.bold());
        addBtn.setTextColor(pal.onAccentPrimary);
        addBtn.setGravity(Gravity.CENTER);
        addBtn.setMinHeight(dp(44));
        addBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        addBtn.setMaxLines(2);
        addBtn.setEllipsize(TextUtils.TruncateAt.END);
        addBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(12), pal.accentPrimary, pal.accentSecondary));
        ColgramMenuChrome.attachSpringPress(addBtn);
        addBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            openAddAccount(fragment, currentAccount);
        });
        actions.addView(addBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.35f, Gravity.CENTER_VERTICAL, 6, 0, 0, 0));
        root.addView(actions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Full persistent backup / restore row (survives app updates AND full uninstall + reinstall)
        LinearLayout backupRow = new LinearLayout(activity);
        backupRow.setOrientation(LinearLayout.HORIZONTAL);
        backupRow.setGravity(Gravity.CENTER);
        backupRow.setPadding(0, dp(8), 0, dp(2));

        TextView fullBackupBtn = new TextView(activity);
        fullBackupBtn.setText("Полный бэкап (на диск)");
        fullBackupBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        fullBackupBtn.setTypeface(AndroidUtilities.bold());
        fullBackupBtn.setTextColor(pal.textPrimary);
        fullBackupBtn.setGravity(Gravity.CENTER);
        fullBackupBtn.setMinHeight(dp(42));
        fullBackupBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        fullBackupBtn.setMaxLines(2);
        fullBackupBtn.setEllipsize(TextUtils.TruncateAt.END);
        ColgramMenuChrome.attachTactileFeedback(fullBackupBtn, 12, pal.chipSurface, pal.borderSubtle, pal.accentSoft);
        fullBackupBtn.setOnClickListener(v -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            ColgramUiKit.showInputSheet(
                    activity,
                    null,
                    R.drawable.msg_archive,
                    "Сохранить в Documents/ColgramBackup",
                    "AES-256 резервная копия всех аккаунтов и настроек",
                    "Мастер-пароль (мин. 4 символа)",
                    null,
                    android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    true,
                    !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure(),
                    true,
                    "Сохранить",
                    rawPass -> {
                        String pass = rawPass != null ? rawPass : "";
                        if (pass.length() < 4) {
                            ColgramUiKit.showNotice(ctx, R.drawable.msg_info, "Минимум 4 символа", true);
                            return;
                        }
                        final char[] passChars = pass.toCharArray();
                        fullBackupBtn.setEnabled(false);
                        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                            try {
                                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                                    if (UserConfig.getInstance(a).isClientActivated()) {
                                        UserConfig.getInstance(a).saveConfig(true);
                                    }
                                }
                                ColgramPersistentBackup.BackupResult res = ColgramPersistentBackup.backupNow(ctx, passChars);
                                AndroidUtilities.runOnUIThread(() -> {
                                    fullBackupBtn.setEnabled(true);
                                    if (res.success) {
                                        ColgramUiKit.showNotice(ctx, R.drawable.msg_archive,
                                                "Сохранено (" + res.accountCount + " акк.) -> " + res.location, false);
                                    } else {
                                        ColgramUiKit.showNotice(ctx, R.drawable.msg_info,
                                                "Ошибка бэкапа: " + res.error, true);
                                    }
                                });
                            } finally {
                                java.util.Arrays.fill(passChars, '\0');
                            }
                        });
                    },
                    null,
                    null
            );
        });
        backupRow.addView(fullBackupBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

        TextView restoreBtn = new TextView(activity);
        restoreBtn.setText("Восстановить копию");
        restoreBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        restoreBtn.setTypeface(AndroidUtilities.bold());
        restoreBtn.setTextColor(pal.accentPrimary);
        restoreBtn.setGravity(Gravity.CENTER);
        restoreBtn.setMinHeight(dp(42));
        restoreBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        restoreBtn.setMaxLines(2);
        restoreBtn.setEllipsize(TextUtils.TruncateAt.END);
        ColgramMenuChrome.attachTactileFeedback(restoreBtn, 12, pal.chipSurface, pal.borderSubtle, pal.accentSoft);
        restoreBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            launchPersistentBackupRestore(activity);
        });
        backupRow.addView(restoreBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 6, 0, 0, 0));
        root.addView(backupRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView singleExportImportBtn = new TextView(activity);
        singleExportImportBtn.setText("Экспорт / импорт отдельного аккаунта (.colgram-acc)");
        singleExportImportBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        singleExportImportBtn.setTypeface(AndroidUtilities.bold());
        singleExportImportBtn.setTextColor(pal.textPrimary);
        singleExportImportBtn.setGravity(Gravity.CENTER);
        singleExportImportBtn.setMinHeight(dp(42));
        singleExportImportBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        singleExportImportBtn.setMaxLines(2);
        singleExportImportBtn.setEllipsize(TextUtils.TruncateAt.END);
        ColgramMenuChrome.attachTactileFeedback(singleExportImportBtn, 12, pal.chipSurface, pal.borderSubtle, pal.accentSoft);
        singleExportImportBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            showAccountExportImportSheet(fragment);
        });
        root.addView(singleExportImportBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 2));

        final int maxH = Math.round(AndroidUtilities.displaySize.y * 0.72f);
        ScrollView scroll = new ScrollView(activity) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int hMode = View.MeasureSpec.getMode(heightMeasureSpec);
                int hSize = View.MeasureSpec.getSize(heightMeasureSpec);
                int capped = (hMode == View.MeasureSpec.UNSPECIFIED)
                        ? View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
                        : View.MeasureSpec.makeMeasureSpec(Math.min(hSize, maxH), hMode);
                super.onMeasure(widthMeasureSpec, capped);
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(root);

        org.telegram.ui.ActionBar.BottomSheet.Builder builder =
                new org.telegram.ui.ActionBar.BottomSheet.Builder(activity, false, fragment.getResourceProvider());
        builder.setApplyTopPadding(false);
        builder.setCustomView(scroll);
        org.telegram.ui.ActionBar.BottomSheet sheet = builder.create();
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, scroll, pal);
        holder[0] = sheet;
        fragment.showDialog(sheet);
    }

    private static final java.util.concurrent.atomic.AtomicBoolean VAULT_RESTORE_IN_PROGRESS =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static void performLogoutAndDrain(int targetSlot) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            MessagesController.getInstance(targetSlot).performLogout(0);
            return;
        }
        final java.util.concurrent.CountDownLatch logoutLatch = new java.util.concurrent.CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                MessagesController.getInstance(targetSlot).performLogout(0);
            } finally {
                logoutLatch.countDown();
            }
        });
        try {
            logoutLatch.await(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        final java.util.concurrent.CountDownLatch storageLatch = new java.util.concurrent.CountDownLatch(1);
        try {
            org.telegram.messenger.MessagesStorage.getInstance(targetSlot).getStorageQueue()
                    .postRunnable(storageLatch::countDown);
            storageLatch.await(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            storageLatch.countDown();
        }
        final java.util.concurrent.CountDownLatch stageLatch = new java.util.concurrent.CountDownLatch(1);
        try {
            org.telegram.messenger.Utilities.stageQueue.postRunnable(stageLatch::countDown);
            stageLatch.await(1, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            stageLatch.countDown();
        }
    }

    private static void clearPendingExportPassphrase() {
        char[] prev = pendingExportPassphrase;
        pendingExportPassphrase = null;
        if (prev != null) {
            java.util.Arrays.fill(prev, '\0');
        }
    }

    private static void clearPendingSingleExportBytes() {
        byte[] prev = pendingSingleExportBytes;
        pendingSingleExportBytes = null;
        if (prev != null) {
            java.util.Arrays.fill(prev, (byte) 0);
        }
    }

    private static void restoreVaultAccountAndRelaunch(Activity activity, ColgramAccountManager.VaultEntry entry) {
        if (activity == null || entry == null) return;
        final Context ctx = activity.getApplicationContext();
        // If already present in a native slot, switch cleanly without restart.
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig cfg = UserConfig.getInstance(a);
            if (cfg.isClientActivated()) {
                long uid = cfg.getCurrentUser() != null ? cfg.getCurrentUser().id : cfg.getClientUserId();
                if (entry.userId > 0 && uid == entry.userId) {
                    if (LaunchActivity.instance != null) {
                        LaunchActivity.instance.switchToAccount(a, true);
                    }
                    return;
                }
            }
        }
        if (!VAULT_RESTORE_IN_PROGRESS.compareAndSet(false, true)) {
            ColgramUiKit.showNotice(ctx, R.drawable.msg_info, "Переключение аккаунта уже выполняется…", false);
            return;
        }
        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
            try {
                Integer freeSlot = findFreeNativeSlot();
                int targetSlot;
                if (freeSlot != null) {
                    targetSlot = freeSlot;
                } else {
                    boolean[] pinned = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
                    long[] lastUsed = new long[UserConfig.MAX_ACCOUNT_COUNT];
                    for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                        UserConfig cfg = UserConfig.getInstance(a);
                        long uid = cfg.getCurrentUser() != null ? cfg.getCurrentUser().id : cfg.getClientUserId();
                        pinned[a] = ColgramAccountManager.isAccountPinned(ctx, uid, a);
                        lastUsed[a] = cfg.loginTime;
                    }
                    targetSlot = ColgramAccountVaultPolicy.pickEvictableSlotAllowPinnedFallback(
                            pinned, lastUsed, UserConfig.selectedAccount);
                }

                ColgramAccountManager.VaultBundle bundle = ColgramAccountManager.readVaultBundle(ctx, entry.vaultKey);
                if (bundle == null) {
                    AndroidUtilities.runOnUIThread(() ->
                            ColgramUiKit.showNotice(ctx, R.drawable.msg_info, "Ошибка расшифровки аккаунта", true));
                    return;
                }

                if (UserConfig.getInstance(targetSlot).isClientActivated()) {
                    if (!archiveNativeSlot(ctx, targetSlot)) {
                        AndroidUtilities.runOnUIThread(() ->
                                ColgramUiKit.showNotice(ctx, R.drawable.msg_info, "Не удалось сохранить текущий слот", true));
                        return;
                    }
                    performLogoutAndDrain(targetSlot);
                    ColgramAccountManager.clearBotTokenForSlot(ctx, targetSlot);
                    ColgramPostButtonsBridge.clearAllForAccount(targetSlot);
                }

                if (!ColgramAccountManager.writeVaultBundleToSlot(ctx, bundle, targetSlot)) {
                    AndroidUtilities.runOnUIThread(() ->
                            ColgramUiKit.showNotice(ctx, R.drawable.msg_info, "Ошибка записи сессии в слот", true));
                    return;
                }

                AndroidUtilities.runOnUIThread(() -> {
                    ColgramUiKit.showNotice(ctx, R.drawable.msg_secret, "Переключение на " + entry.name + "...", false);
                    try {
                        Intent relaunch = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
                        if (relaunch != null) {
                            relaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                            if (!activity.isFinishing() && !activity.isDestroyed()) {
                                activity.startActivity(relaunch);
                            } else {
                                ctx.startActivity(relaunch);
                            }
                        }
                    } catch (Throwable ignored) {}
                    AndroidUtilities.runOnUIThread(() ->
                            android.os.Process.killProcess(android.os.Process.myPid()), 220L);
                });
            } catch (Throwable t) {
                AndroidUtilities.runOnUIThread(() ->
                        ColgramUiKit.showNotice(ctx, R.drawable.msg_info, "Ошибка переключения: " + t.getMessage(), true));
            } finally {
                VAULT_RESTORE_IN_PROGRESS.set(false);
            }
        });
    }

    private static Integer findFreeNativeSlot() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig cfg = UserConfig.getInstance(a);
            cfg.loadConfig();
            if (!cfg.isClientActivated()) {
                return a;
            }
        }
        return null;
    }

    public static final int REQ_EXPORT_SINGLE_ACCOUNT = 9475;
    public static final int REQ_IMPORT_SINGLE_ACCOUNT = 9476;
    public static final int REQ_EXPORT_SETTINGS = 9477;
    public static final int REQ_IMPORT_SETTINGS = 9478;

    private static volatile char[] pendingExportPassphrase = null;
    private static volatile byte[] pendingSingleExportBytes = null;
    private static volatile boolean pendingExportSettingsIncludeNetwork = false;
    private static volatile Runnable pendingImportSettingsOnApplied = null;

    /**
     * Interactive sheet for passphrase-encrypted single-account (.colgram-acc) export & import,
     * live tgnet.dat auth_key inspection, optional Telethon v1 StringSession export/import,
     * and honest Android UID/SELinux sandbox isolation guidance.
     */
    public static void showAccountExportImportSheet(BaseFragment fragment) {
        if (fragment == null || fragment.isFinishing()) return;
        final Activity activity = fragment.getParentActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context ctx = activity.getApplicationContext();

        final org.telegram.ui.ActionBar.BottomSheet[] holder = new org.telegram.ui.ActionBar.BottomSheet[1];
        final Theme.ResourcesProvider rp = fragment.getResourceProvider();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(12), dp(18), dp(18));

        root.addView(ColgramUiKit.makeDragHandle(activity, pal),
                LayoutHelper.createLinear(ColgramUiKit.HANDLE_WIDTH_DP, ColgramUiKit.HANDLE_HEIGHT_DP,
                        Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14));

        root.addView(ColgramUiKit.makeSheetHeader(
                activity, pal, R.drawable.msg_share, ColgramMenuChrome.COLOR_INDIGO,
                "Экспорт и импорт аккаунтов",
                "Зашифрованный архив .colgram-acc и tgnet.dat",
                null,
                () -> {
                    if (holder[0] != null) holder[0].dismiss();
                }), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout infoCard = new LinearLayout(activity);
        infoCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable infoBg = new GradientDrawable();
        infoBg.setColor(pal.chipSurface);
        infoBg.setCornerRadius(dp(12));
        infoCard.setBackground(infoBg);
        infoCard.setPadding(dp(12), dp(10), dp(12), dp(10));

        TextView sandboxNote = new TextView(activity);
        sandboxNote.setText(ColgramAccountVaultPolicy.SANDBOX_ISOLATION_NOTICE_RU
                + "\n\n" + ColgramAccountVaultPolicy.DUPLICATE_AUTH_KEY_WARNING_RU
                + "\n\nДля входа с Telegram Desktop / официального клиента без выгрузки ключа используйте вход по QR-коду (Настройки -> Устройства).");
        sandboxNote.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        sandboxNote.setTextColor(pal.textSecondary);
        infoCard.addView(sandboxNote);
        root.addView(infoCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        TextView exportHeader = new TextView(activity);
        exportHeader.setText("Экспорт аккаунта (AES-256-GCM .colgram-acc / tgnet.dat)");
        exportHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        exportHeader.setTypeface(AndroidUtilities.bold());
        exportHeader.setTextColor(pal.accentPrimary);
        exportHeader.setPadding(dp(4), dp(2), dp(4), dp(6));
        root.addView(exportHeader);

        ArrayList<Integer> activeSlots = new ArrayList<>();
        HashSet<Long> activeUserIds = new HashSet<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig cfg = UserConfig.getInstance(a);
            cfg.loadConfig();
            if (cfg.isClientActivated()) {
                activeSlots.add(a);
                long uid = cfg.getCurrentUser() != null ? cfg.getCurrentUser().id : cfg.getClientUserId();
                if (uid > 0) activeUserIds.add(uid);
            }
        }
        activeSlots = sortActiveSlots(ctx, activeSlots);

        for (final int slot : activeSlots) {
            final UserConfig cfg = UserConfig.getInstance(slot);
            final TLRPC.User u = cfg.getCurrentUser();
            final long uid = u != null ? u.id : cfg.getClientUserId();
            final String uName = u != null ? UserObject.getUserName(u) : ("Слот " + (slot + 1));
            final String uNick = u != null && u.username != null ? u.username : "";
            final String uPhone = u != null && u.phone != null ? u.phone : "";
            final boolean isBot = u != null && u.bot;
            final ColgramBackupCodec.TgnetSessionInfo tgInfo = ColgramAccountManager.inspectNativeSlotSession(ctx, slot);

            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setColor(pal.cardSurface);
            cardBg.setCornerRadius(dp(14));
            cardBg.setStroke(1, ColgramUiKit.withAlpha(pal.textPrimary, pal.dark ? 0x14 : 0x0C));
            card.setBackground(cardBg);
            card.setPadding(dp(14), dp(12), dp(14), dp(12));

            TextView rowTitle = new TextView(activity);
            rowTitle.setText(uName + (uNick.isEmpty() ? "" : " (@" + uNick + ")"));
            rowTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            rowTitle.setTypeface(AndroidUtilities.bold());
            rowTitle.setTextColor(pal.textPrimary);
            card.addView(rowTitle);

            String dcLabel = tgInfo != null
                    ? ("tgnet.dat: DC" + tgInfo.dcId + " · auth_key 256B OK")
                    : "tgnet.dat: локальная сессия слота " + (slot + 1);
            TextView rowSub = new TextView(activity);
            rowSub.setText("ID " + uid + " · " + dcLabel);
            rowSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            rowSub.setTextColor(pal.textSecondary);
            card.addView(rowSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 8));

            TextView expAccBtn = new TextView(activity);
            expAccBtn.setText("Экспорт файла");
            expAccBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            expAccBtn.setTypeface(AndroidUtilities.bold());
            expAccBtn.setTextColor(pal.onAccentPrimary);
            expAccBtn.setGravity(Gravity.CENTER);
            expAccBtn.setMinHeight(dp(42));
            expAccBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
            expAccBtn.setMaxLines(2);
            expAccBtn.setEllipsize(TextUtils.TruncateAt.END);
            expAccBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(10), pal.accentPrimary, pal.accentSecondary));
            expAccBtn.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                promptExportSlotArchive(activity, slot, uid, uName, uNick, uPhone, isBot);
            });

            TextView strBtn = null;
            if (tgInfo != null && !isBot) {
                strBtn = new TextView(activity);
                strBtn.setText("StringSession");
                strBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                strBtn.setTypeface(AndroidUtilities.bold());
                strBtn.setTextColor(pal.textPrimary);
                strBtn.setGravity(Gravity.CENTER);
                strBtn.setMinHeight(dp(42));
                strBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
                strBtn.setMaxLines(2);
                strBtn.setEllipsize(TextUtils.TruncateAt.END);
                ColgramMenuChrome.attachTactileFeedback(strBtn, 10, pal.chipSurface, pal.borderSubtle, pal.accentSoft);
                strBtn.setOnClickListener(v -> {
                    if (holder[0] != null) holder[0].dismiss();
                    promptCopyStringSession(activity, slot, uName);
                });
            }

            LinearLayout btnRow = ColgramUiKit.buildAdaptiveActionButtons(activity, strBtn, expAccBtn, 0.9f, 1.25f);
            card.addView(btnRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            root.addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        List<ColgramAccountManager.VaultEntry> allVault = ColgramAccountManager.listVaultedAccounts(ctx);
        for (final ColgramAccountManager.VaultEntry entry : allVault) {
            if (entry.userId > 0 && activeUserIds.contains(entry.userId)) continue;
            LinearLayout vRow = new LinearLayout(activity);
            vRow.setOrientation(LinearLayout.HORIZONTAL);
            vRow.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable vBg = new GradientDrawable();
            vBg.setColor(pal.cardSurface);
            vBg.setCornerRadius(dp(14));
            vBg.setStroke(1, ColgramUiKit.withAlpha(pal.textPrimary, pal.dark ? 0x14 : 0x0C));
            vRow.setBackground(vBg);
            vRow.setPadding(dp(14), dp(10), dp(12), dp(10));

            TextView vName = new TextView(activity);
            vName.setText("Сейф: " + (TextUtils.isEmpty(entry.name) ? ("ID " + entry.userId) : entry.name));
            vName.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            vName.setTypeface(AndroidUtilities.bold());
            vName.setTextColor(pal.textPrimary);
            vRow.addView(vName, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

            TextView vExpBtn = new TextView(activity);
            vExpBtn.setText("Экспорт файла");
            vExpBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            vExpBtn.setTypeface(AndroidUtilities.bold());
            vExpBtn.setTextColor(pal.accentPrimary);
            vExpBtn.setGravity(Gravity.CENTER);
            vExpBtn.setMinHeight(dp(36));
            vExpBtn.setMaxLines(2);
            vExpBtn.setEllipsize(TextUtils.TruncateAt.END);
            vExpBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
            ColgramMenuChrome.attachTactileFeedback(vExpBtn, 8, pal.chipSurface, pal.borderSubtle, pal.accentSoft);
            vExpBtn.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                promptExportVaultEntryArchive(activity, entry);
            });
            vRow.addView(vExpBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            root.addView(vRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
        }

        TextView importHeader = new TextView(activity);
        importHeader.setText("Импорт в свободный слот / сейф Colgram");
        importHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        importHeader.setTypeface(AndroidUtilities.bold());
        importHeader.setTextColor(pal.accentPrimary);
        importHeader.setPadding(dp(4), dp(8), dp(4), dp(6));
        root.addView(importHeader);

        TextView impFileBtn = new TextView(activity);
        impFileBtn.setText("Импорт .colgram-acc");
        impFileBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        impFileBtn.setTypeface(AndroidUtilities.bold());
        impFileBtn.setTextColor(pal.onAccentPrimary);
        impFileBtn.setGravity(Gravity.CENTER);
        impFileBtn.setMinHeight(dp(42));
        impFileBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        impFileBtn.setMaxLines(2);
        impFileBtn.setEllipsize(TextUtils.TruncateAt.END);
        impFileBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(dp(12), pal.accentPrimary, pal.accentSecondary));
        impFileBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            launchSingleAccountImport(activity);
        });

        TextView impStrBtn = new TextView(activity);
        impStrBtn.setText("Вставить StringSession");
        impStrBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        impStrBtn.setTypeface(AndroidUtilities.bold());
        impStrBtn.setTextColor(pal.textPrimary);
        impStrBtn.setGravity(Gravity.CENTER);
        impStrBtn.setMinHeight(dp(42));
        impStrBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        impStrBtn.setMaxLines(2);
        impStrBtn.setEllipsize(TextUtils.TruncateAt.END);
        ColgramMenuChrome.attachTactileFeedback(impStrBtn, 12, pal.chipSurface, pal.borderSubtle, pal.accentSoft);
        impStrBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            promptImportTelethonStringSession(activity);
        });

        LinearLayout importActions = ColgramUiKit.buildAdaptiveActionButtons(activity, impStrBtn, impFileBtn, 1f, 1f);
        root.addView(importActions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final int maxH = Math.round(AndroidUtilities.displaySize.y * 0.78f);
        ScrollView scroll = new ScrollView(activity) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int hMode = View.MeasureSpec.getMode(heightMeasureSpec);
                int hSize = View.MeasureSpec.getSize(heightMeasureSpec);
                int capped = (hMode == View.MeasureSpec.UNSPECIFIED)
                        ? View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
                        : View.MeasureSpec.makeMeasureSpec(Math.min(hSize, maxH), hMode);
                super.onMeasure(widthMeasureSpec, capped);
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(root);

        org.telegram.ui.ActionBar.BottomSheet.Builder builder =
                new org.telegram.ui.ActionBar.BottomSheet.Builder(activity, false, fragment.getResourceProvider());
        builder.setApplyTopPadding(false);
        builder.setCustomView(scroll);
        org.telegram.ui.ActionBar.BottomSheet sheet = builder.create();
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, scroll, pal);
        holder[0] = sheet;
        fragment.showDialog(sheet);
    }

    private static void promptExportSlotArchive(
            Activity activity, int slot, long uid, String name, String username, String phone, boolean isBot) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context appCtx = activity.getApplicationContext();
        ColgramUiKit.showInputSheet(
                activity,
                null,
                R.drawable.msg_secret,
                "Экспорт аккаунта (.colgram-acc)",
                "Сессия (tgnet.dat + userconfing) будет зашифрована AES-256-GCM.\n" + ColgramAccountVaultPolicy.DUPLICATE_AUTH_KEY_WARNING_RU,
                "Пароль шифрования (мин. 4 символа)",
                null,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                true,
                !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure(),
                true,
                "Выбрать место сохранения",
                rawPass -> {
                    String pass = rawPass != null ? rawPass : "";
                    if (pass.length() < ColgramBackupCodec.MIN_EXPORT_PASSPHRASE_LEN) {
                        ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Пароль должен содержать минимум 4 символа", true);
                        return;
                    }
                    final char[] chars = pass.toCharArray();
                    org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                        try {
                            UserConfig.getInstance(slot).saveConfig(true);
                            byte[] blob = ColgramAccountManager.exportNativeSlotToEncryptedArchive(
                                    appCtx, slot, uid, name, username, phone, isBot, chars);
                            final String suggested = ColgramAccountVaultPolicy.buildExportFileName(username, uid);
                            AndroidUtilities.runOnUIThread(() -> launchSingleAccountSaveIntent(activity, blob, suggested));
                        } catch (Throwable t) {
                            AndroidUtilities.runOnUIThread(() ->
                                    ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Ошибка подготовки .colgram-acc: " + t.getMessage(), true));
                        } finally {
                            java.util.Arrays.fill(chars, '\0');
                        }
                    });
                },
                null,
                null
        );
    }

    private static void promptExportVaultEntryArchive(Activity activity, ColgramAccountManager.VaultEntry entry) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context appCtx = activity.getApplicationContext();
        ColgramUiKit.showInputSheet(
                activity,
                null,
                R.drawable.msg_secret,
                "Экспорт из сейфа (.colgram-acc)",
                "Задайте пароль шифрования для переноса аккаунта " + entry.name,
                "Пароль шифрования (мин. 4 символа)",
                null,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                true,
                !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure(),
                true,
                "Сохранить .colgram-acc",
                rawPass -> {
                    String pass = rawPass != null ? rawPass : "";
                    if (pass.length() < ColgramBackupCodec.MIN_EXPORT_PASSPHRASE_LEN) {
                        ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Пароль должен содержать минимум 4 символа", true);
                        return;
                    }
                    final char[] chars = pass.toCharArray();
                    org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                        try {
                            byte[] blob = ColgramAccountManager.exportVaultEntryToEncryptedArchive(appCtx, entry.vaultKey, chars);
                            final String suggested = ColgramAccountVaultPolicy.buildExportFileName(entry.username, entry.userId);
                            AndroidUtilities.runOnUIThread(() -> launchSingleAccountSaveIntent(activity, blob, suggested));
                        } catch (Throwable t) {
                            AndroidUtilities.runOnUIThread(() ->
                                    ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Ошибка экспорта: " + t.getMessage(), true));
                        } finally {
                            java.util.Arrays.fill(chars, '\0');
                        }
                    });
                },
                null,
                null
        );
    }

    private static void promptCopyStringSession(Activity activity, int slot, String accountName) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context appCtx = activity.getApplicationContext();
        ColgramUiKit.showInputSheet(
                activity,
                null,
                R.drawable.msg_secret,
                "Экспорт Telethon StringSession",
                "Внимание: StringSession даёт полный доступ к аккаунту без пароля! "
                        + ColgramAccountVaultPolicy.DUPLICATE_AUTH_KEY_WARNING_RU
                        + "\nВведите слово EXPORT для копирования в буфер обмена.",
                "Введите EXPORT",
                null,
                android.text.InputType.TYPE_CLASS_TEXT,
                false,
                !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure(),
                true,
                "Скопировать StringSession",
                confirmTxt -> {
                    if (confirmTxt == null || !"EXPORT".equalsIgnoreCase(confirmTxt.trim())) {
                        ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Экспорт отменён (нужно ввести EXPORT)", true);
                        return;
                    }
                    org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                        String ss = ColgramAccountManager.exportNativeSlotStringSession(appCtx, slot);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (TextUtils.isEmpty(ss)) {
                                ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Не удалось извлечь 256B auth_key из tgnet.dat", true);
                            } else {
                                AndroidUtilities.addToClipboard(ss);
                                ColgramUiKit.showNotice(appCtx, R.drawable.msg_check_s, "StringSession (" + accountName + ") скопирован в буфер", false);
                            }
                        });
                    });
                },
                null,
                null
        );
    }

    private static void launchSingleAccountSaveIntent(Activity activity, byte[] encryptedBytes, String fileName) {
        if (activity == null || activity.isFinishing()) {
            if (encryptedBytes != null) java.util.Arrays.fill(encryptedBytes, (byte) 0);
            return;
        }
        clearPendingSingleExportBytes();
        pendingSingleExportBytes = encryptedBytes;
        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/octet-stream");
            intent.putExtra(Intent.EXTRA_TITLE, fileName);
            activity.startActivityForResult(intent, REQ_EXPORT_SINGLE_ACCOUNT);
        } catch (Throwable t) {
            clearPendingSingleExportBytes();
            ColgramUiKit.showNotice(activity.getApplicationContext(), R.drawable.msg_info,
                    "Не удалось открыть сохранение файла: " + t.getMessage(), true);
        }
    }

    public static void launchSingleAccountImport(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            activity.startActivityForResult(intent, REQ_IMPORT_SINGLE_ACCOUNT);
        } catch (Throwable t) {
            ColgramUiKit.showNotice(activity.getApplicationContext(), R.drawable.msg_info,
                    "Не удалось открыть выбор файла: " + t.getMessage(), true);
        }
    }

    /** Launches Android SAF Save dialog to export all portable settings as {@code .colgram-settings} (v2 JSON). */
    public static void launchSettingsExport(Activity activity, boolean includeNetworkLinks) {
        if (activity == null || activity.isFinishing()) return;
        pendingExportSettingsIncludeNetwork = includeNetworkLinks;
        try {
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.US)
                    .format(new java.util.Date());
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/json");
            intent.putExtra(Intent.EXTRA_TITLE, "colgram_settings_" + stamp + ".colgram-settings");
            activity.startActivityForResult(intent, REQ_EXPORT_SETTINGS);
        } catch (Throwable t) {
            pendingExportSettingsIncludeNetwork = false;
            ColgramUiKit.showNotice(activity.getApplicationContext(), R.drawable.msg_info,
                    "Не удалось открыть сохранение файла: " + t.getMessage(), true);
        }
    }

    /** Launches Android SAF Open dialog to import a {@code .colgram-settings} (v2/v1/encrypted) file. */
    public static void launchSettingsImport(Activity activity, Runnable onApplied) {
        if (activity == null || activity.isFinishing()) return;
        pendingImportSettingsOnApplied = onApplied;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            activity.startActivityForResult(intent, REQ_IMPORT_SETTINGS);
        } catch (Throwable t) {
            pendingImportSettingsOnApplied = null;
            ColgramUiKit.showNotice(activity.getApplicationContext(), R.drawable.msg_info,
                    "Не удалось открыть выбор файла: " + t.getMessage(), true);
        }
    }

    /** Refreshes all live UI surfaces after a settings import so changes apply immediately without restart. */
    public static void notifySettingsImportedLiveReload(Context appCtx) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                ColgramBottomBarConfig.invalidateCache();
            } catch (Throwable ignored) {}
            try {
                ColgramQuickBarView.notifyExternalStateChanged();
            } catch (Throwable ignored) {}
            try {
                ColgramAeroStyler.invalidateKolitiAvatarCache();
            } catch (Throwable ignored) {}
            try {
                org.telegram.messenger.NotificationCenter.getGlobalInstance().postNotificationName(
                        org.telegram.messenger.NotificationCenter.didSetNewTheme, Theme.isCurrentThemeNight(), true, false);
            } catch (Throwable ignored) {}
        });
    }

    private static void promptImportTelethonStringSession(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context appCtx = activity.getApplicationContext();
        ColgramUiKit.showInputSheet(
                activity,
                null,
                R.drawable.msg_secret,
                "Импорт Telethon StringSession (v1)",
                "Вставьте строку сессии, начинающуюся с '1...'. Сессия будет сконвертирована в нативный tgnet.dat и загружена в свободный слот.",
                "1BVtsO...",
                null,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                false,
                !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure(),
                true,
                "Импортировать сессию",
                rawSession -> {
                    final String clean = rawSession != null ? rawSession.trim() : "";
                    if (clean.length() < 340 || clean.charAt(0) != '1') {
                        ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Некорректная строка Telethon StringSession v1", true);
                        return;
                    }
                    org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                        try {
                            int targetSlot = prepareTargetSlotForImport(appCtx);
                            ColgramAccountManager.VaultEntry entry = ColgramAccountManager.importTelethonStringSession(
                                    appCtx, clean, 0L, null, targetSlot);
                            AndroidUtilities.runOnUIThread(() -> relaunchIntoImportedAccount(activity, entry.name));
                        } catch (Throwable t) {
                            AndroidUtilities.runOnUIThread(() ->
                                    ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Ошибка импорта StringSession: " + t.getMessage(), true));
                        }
                    });
                },
                null,
                null
        );
    }

    private static int prepareTargetSlotForImport(Context ctx) {
        Integer free = findFreeNativeSlot();
        if (free != null) {
            return free;
        }
        boolean[] pinned = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
        long[] lastUsed = new long[UserConfig.MAX_ACCOUNT_COUNT];
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig cfg = UserConfig.getInstance(a);
            cfg.loadConfig();
            long uid = cfg.getCurrentUser() != null ? cfg.getCurrentUser().id : cfg.getClientUserId();
            pinned[a] = ColgramAccountManager.isAccountPinned(ctx, uid, a);
            lastUsed[a] = cfg.loginTime;
        }
        int targetSlot = ColgramAccountVaultPolicy.pickEvictableSlotAllowPinnedFallback(
                pinned, lastUsed, UserConfig.selectedAccount);
        if (targetSlot >= 0 && UserConfig.getInstance(targetSlot).isClientActivated()) {
            if (!archiveNativeSlot(ctx, targetSlot)) {
                throw new IllegalStateException("Не удалось зашифровать занятый слот в сейф");
            }
            performLogoutAndDrain(targetSlot);
            ColgramAccountManager.clearBotTokenForSlot(ctx, targetSlot);
            ColgramPostButtonsBridge.clearAllForAccount(targetSlot);
        }
        return targetSlot;
    }

    private static void relaunchIntoImportedAccount(Activity activity, String label) {
        Context ctx = activity.getApplicationContext();
        ColgramUiKit.showNotice(ctx, R.drawable.msg_check_s,
                "Аккаунт " + (TextUtils.isEmpty(label) ? "" : label + " ") + "импортирован. Перезапуск…", false);
        Intent relaunch = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
        if (relaunch != null) {
            relaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            activity.startActivity(relaunch);
        }
        AndroidUtilities.runOnUIThread(() ->
                android.os.Process.killProcess(android.os.Process.myPid()), 160L);
    }

    /** Opens Android SAF picker pre-navigated to Documents/ColgramBackup to restore a full backup. */
    public static void launchPersistentBackupRestore(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        try {
            activity.startActivityForResult(
                    ColgramPersistentBackup.buildOpenBackupIntent(),
                    ColgramPersistentBackup.REQ_RESTORE_PERSISTENT_BACKUP);
        } catch (Throwable t) {
            ColgramUiKit.showNotice(activity.getApplicationContext(), R.drawable.msg_info,
                    "Не удалось открыть выбор файла: " + t.getMessage(), true);
        }
    }

    /** Opens Android SAF save dialog to export a portable passphrase-encrypted full backup. */
    public static void launchPersistentBackupExport(Activity activity, char[] optionalPassphrase) {
        if (activity == null || activity.isFinishing()) return;
        clearPendingExportPassphrase();
        pendingExportPassphrase = optionalPassphrase != null && optionalPassphrase.length > 0
                ? java.util.Arrays.copyOf(optionalPassphrase, optionalPassphrase.length) : null;
        try {
            activity.startActivityForResult(
                    ColgramPersistentBackup.buildCreateBackupIntent(),
                    ColgramPersistentBackup.REQ_EXPORT_PERSISTENT_BACKUP);
        } catch (Throwable t) {
            clearPendingExportPassphrase();
            ColgramUiKit.showNotice(activity.getApplicationContext(), R.drawable.msg_info,
                    "Не удалось открыть сохранение файла: " + t.getMessage(), true);
        }
    }

    /** Handles SAF results from LaunchActivity.onActivityResult for full-vault backup & single-account export/import. */
    public static boolean onPersistentBackupActivityResult(Activity activity, int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_EXPORT_SINGLE_ACCOUNT) {
            final byte[] payload = pendingSingleExportBytes;
            pendingSingleExportBytes = null;
            if (activity == null || resultCode != Activity.RESULT_OK || data == null || data.getData() == null || payload == null) {
                if (payload != null) java.util.Arrays.fill(payload, (byte) 0);
                return true;
            }
            final android.net.Uri uri = data.getData();
            final Context appCtx = activity.getApplicationContext();
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                try (java.io.OutputStream os = appCtx.getContentResolver().openOutputStream(uri, "wt")) {
                    if (os == null) throw new IllegalStateException("Не удалось открыть файл для записи");
                    os.write(payload);
                    os.flush();
                    AndroidUtilities.runOnUIThread(() ->
                            ColgramUiKit.showNotice(appCtx, R.drawable.msg_check_s, "Файл аккаунта (.colgram-acc) сохранён!", false));
                } catch (Throwable t) {
                    AndroidUtilities.runOnUIThread(() ->
                            ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Ошибка записи .colgram-acc: " + t.getMessage(), true));
                } finally {
                    java.util.Arrays.fill(payload, (byte) 0);
                }
            });
            return true;
        }
        if (requestCode == REQ_IMPORT_SINGLE_ACCOUNT) {
            if (activity == null || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                return true;
            }
            final android.net.Uri uri = data.getData();
            final Context appCtx = activity.getApplicationContext();
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                try {
                    final byte[] blob = ColgramPersistentBackup.readUriBytes(appCtx, uri);
                    if (!ColgramBackupCodec.isPassphraseProtected(blob)) {
                        AndroidUtilities.runOnUIThread(() ->
                                ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Выбранный файл не является зашифрованным .colgram-acc", true));
                        return;
                    }
                    AndroidUtilities.runOnUIThread(() -> promptSingleAccountImportPassphrase(activity, blob));
                } catch (Throwable t) {
                    AndroidUtilities.runOnUIThread(() ->
                            ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Ошибка чтения файла: " + t.getMessage(), true));
                }
            });
            return true;
        }
        if (requestCode == REQ_EXPORT_SETTINGS) {
            final boolean includeNet = pendingExportSettingsIncludeNetwork;
            pendingExportSettingsIncludeNetwork = false;
            if (activity == null || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                return true;
            }
            final android.net.Uri uri = data.getData();
            final Context appCtx = activity.getApplicationContext();
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                try {
                    String json = org.colgram.core.ColgramSettingsBackup.exportToJson(appCtx, includeNet);
                    byte[] bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    try (java.io.OutputStream os = appCtx.getContentResolver().openOutputStream(uri, "wt")) {
                        if (os == null) throw new IllegalStateException("Не удалось открыть файл для записи");
                        os.write(bytes);
                        os.flush();
                    }
                    AndroidUtilities.runOnUIThread(() ->
                            ColgramUiKit.showNotice(appCtx, R.drawable.msg_check_s,
                                    includeNet
                                            ? "Настройки (+ VPN/прокси) сохранены в .colgram-settings!"
                                            : "Все настройки сохранены в .colgram-settings!",
                                    false));
                } catch (Throwable t) {
                    AndroidUtilities.runOnUIThread(() ->
                            ColgramUiKit.showNotice(appCtx, R.drawable.msg_info,
                                    "Ошибка экспорта настроек: " + t.getMessage(), true));
                }
            });
            return true;
        }
        if (requestCode == REQ_IMPORT_SETTINGS) {
            final Runnable onApplied = pendingImportSettingsOnApplied;
            pendingImportSettingsOnApplied = null;
            if (activity == null || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                return true;
            }
            final android.net.Uri uri = data.getData();
            final Context appCtx = activity.getApplicationContext();
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                try {
                    byte[] rawBytes = ColgramPersistentBackup.readUriBytes(appCtx, uri);
                    final String payload = new String(rawBytes, java.nio.charset.StandardCharsets.UTF_8);
                    if (org.colgram.core.ColgramSettingsBackup.isEncryptedBackup(payload)) {
                        AndroidUtilities.runOnUIThread(() -> {
                            if (activity.isFinishing() || activity.isDestroyed()) return;
                            ColgramUiKit.showInputSheet(
                                    activity, null, R.drawable.msg_secret,
                                    "Импорт зашифрованных настроек",
                                    "Введите пароль для расшифровки .colgram-settings",
                                    "Пароль", null,
                                    android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                                    true, !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure(), true, "Импортировать",
                                    rawPass -> {
                                        if (rawPass == null || rawPass.isEmpty()) return;
                                        final char[] chars = rawPass.toCharArray();
                                        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                                            try {
                                                int restored = org.colgram.core.ColgramSettingsBackup.importAuto(appCtx, payload, chars);
                                                notifySettingsImportedLiveReload(appCtx);
                                                AndroidUtilities.runOnUIThread(() -> {
                                                    if (onApplied != null) onApplied.run();
                                                    ColgramUiKit.showNotice(appCtx, R.drawable.msg_check_s,
                                                            "Импортировано настроек: " + restored, false);
                                                });
                                            } catch (Throwable err) {
                                                AndroidUtilities.runOnUIThread(() ->
                                                        ColgramUiKit.showNotice(appCtx, R.drawable.msg_info,
                                                                "Ошибка импорта: " + err.getMessage(), true));
                                            } finally {
                                                java.util.Arrays.fill(chars, '\0');
                                            }
                                        });
                                    }, null, null
                            );
                        });
                        return;
                    }
                    int restored = org.colgram.core.ColgramSettingsBackup.importFromJson(appCtx, payload);
                    notifySettingsImportedLiveReload(appCtx);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (onApplied != null) onApplied.run();
                        ColgramUiKit.showNotice(appCtx, R.drawable.msg_check_s,
                                "Импортировано настроек: " + restored, false);
                    });
                } catch (Throwable t) {
                    AndroidUtilities.runOnUIThread(() ->
                            ColgramUiKit.showNotice(appCtx, R.drawable.msg_info,
                                    "Ошибка импорта настроек: " + t.getMessage(), true));
                }
            });
            return true;
        }
        if (requestCode != ColgramPersistentBackup.REQ_RESTORE_PERSISTENT_BACKUP
                && requestCode != ColgramPersistentBackup.REQ_EXPORT_PERSISTENT_BACKUP) {
            return false;
        }
        if (activity == null || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            clearPendingExportPassphrase();
            return true;
        }
        final android.net.Uri uri = data.getData();
        final Context appCtx = activity.getApplicationContext();

        if (requestCode == ColgramPersistentBackup.REQ_EXPORT_PERSISTENT_BACKUP) {
            final char[] pass = pendingExportPassphrase;
            pendingExportPassphrase = null;
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                try {
                    for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                        if (UserConfig.getInstance(a).isClientActivated()) {
                            UserConfig.getInstance(a).saveConfig(true);
                        }
                    }
                    byte[] encrypted = ColgramPersistentBackup.buildEncryptedBackupBytes(appCtx, pass);
                    try (java.io.OutputStream os = appCtx.getContentResolver().openOutputStream(uri, "wt")) {
                        if (os == null) throw new IllegalStateException("Не удалось открыть поток записи");
                        os.write(encrypted);
                        os.flush();
                    }
                    AndroidUtilities.runOnUIThread(() ->
                            ColgramUiKit.showNotice(appCtx, R.drawable.msg_check_s, "Полная зашифрованная копия сохранена!", false));
                } catch (Throwable t) {
                    AndroidUtilities.runOnUIThread(() ->
                            ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Ошибка экспорта: " + t.getMessage(), true));
                } finally {
                    if (pass != null) java.util.Arrays.fill(pass, '\0');
                }
            });
            return true;
        }

        // Restore flow
        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
            try {
                final byte[] blob = ColgramPersistentBackup.readUriBytes(appCtx, uri);
                if (ColgramPersistentBackup.isPassphraseProtected(blob)) {
                    AndroidUtilities.runOnUIThread(() -> promptRestorePassphraseAndApply(activity, blob));
                } else {
                    ColgramPersistentBackup.RestoreResult res = ColgramPersistentBackup.restoreFromBytes(appCtx, blob, null);
                    AndroidUtilities.runOnUIThread(() -> finishPersistentRestoreUi(activity, res));
                }
            } catch (Throwable t) {
                AndroidUtilities.runOnUIThread(() ->
                        ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Ошибка чтения копии: " + t.getMessage(), true));
            }
        });
        return true;
    }

    private static void promptSingleAccountImportPassphrase(Activity activity, byte[] blob) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context appCtx = activity.getApplicationContext();
        ColgramUiKit.showInputSheet(
                activity,
                null,
                R.drawable.msg_secret,
                "Импорт аккаунта (.colgram-acc)",
                "Введите пароль шифрования от файла .colgram-acc",
                "Пароль от файла аккаунта",
                null,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                true,
                !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure(),
                true,
                "Импортировать",
                rawPass -> {
                    String passStr = rawPass != null ? rawPass : "";
                    if (passStr.isEmpty()) {
                        ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Введите пароль", true);
                        return;
                    }
                    final char[] chars = passStr.toCharArray();
                    org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                        try {
                            ColgramBackupCodec.SingleAccountArchive archive =
                                    ColgramBackupCodec.decodeSingleAccountArchive(blob, chars);
                            // Check if already active in a slot first
                            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                                UserConfig cfg = UserConfig.getInstance(a);
                                cfg.loadConfig();
                                if (cfg.isClientActivated()) {
                                    long uid = cfg.getCurrentUser() != null ? cfg.getCurrentUser().id : cfg.getClientUserId();
                                    if (archive.userId > 0 && uid == archive.userId) {
                                        final int existingSlot = a;
                                        AndroidUtilities.runOnUIThread(() -> {
                                            ColgramUiKit.showNotice(appCtx, R.drawable.msg_check_s, "Аккаунт уже активен — переключаем…", false);
                                            if (LaunchActivity.instance != null) {
                                                LaunchActivity.instance.switchToAccount(existingSlot, true);
                                            }
                                        });
                                        return;
                                    }
                                }
                            }
                            int targetSlot = prepareTargetSlotForImport(appCtx);
                            ColgramAccountManager.VaultEntry entry =
                                    ColgramAccountManager.importSingleAccountArchive(appCtx, archive, targetSlot);
                            AndroidUtilities.runOnUIThread(() -> relaunchIntoImportedAccount(activity, entry.name));
                        } catch (Throwable t) {
                            AndroidUtilities.runOnUIThread(() ->
                                    ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Ошибка импорта .colgram-acc: неверный пароль или повреждён файл", true));
                        } finally {
                            java.util.Arrays.fill(chars, '\0');
                        }
                    });
                },
                null,
                null
        );
    }

    private static void promptRestorePassphraseAndApply(Activity activity, byte[] blob) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final Context appCtx = activity.getApplicationContext();
        ColgramUiKit.showInputSheet(
                activity,
                null,
                R.drawable.msg_secret,
                "Расшифровка копии Colgram",
                "Введите мастер-пароль для расшифровки резервной копии",
                "Пароль от резервной копии",
                null,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                true,
                !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure(),
                true,
                "Восстановить",
                rawPass -> {
                    String passStr = rawPass != null ? rawPass : "";
                    if (passStr.isEmpty()) {
                        ColgramUiKit.showNotice(appCtx, R.drawable.msg_info, "Введите пароль", true);
                        return;
                    }
                    final char[] chars = passStr.toCharArray();
                    org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                        ColgramPersistentBackup.RestoreResult res = ColgramPersistentBackup.restoreFromBytes(appCtx, blob, chars);
                        java.util.Arrays.fill(chars, '\0');
                        AndroidUtilities.runOnUIThread(() -> finishPersistentRestoreUi(activity, res));
                    });
                },
                null,
                null
        );
    }

    private static void finishPersistentRestoreUi(Activity activity, ColgramPersistentBackup.RestoreResult res) {
        Context appCtx = activity.getApplicationContext();
        if (!res.success) {
            ColgramUiKit.showNotice(appCtx, R.drawable.msg_info,
                    res.error.isEmpty() ? "Не удалось восстановить копию" : res.error, true);
            return;
        }
        ColgramUiKit.showNotice(appCtx, R.drawable.msg_check_s,
                "Восстановлено данных: " + res.restoredFiles + " (+сейф: " + res.restoredVaultAccounts + "). Перезапуск…",
                false);
        Intent relaunch = appCtx.getPackageManager().getLaunchIntentForPackage(appCtx.getPackageName());
        if (relaunch != null) {
            relaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            activity.startActivity(relaunch);
        }
        AndroidUtilities.runOnUIThread(() ->
                android.os.Process.killProcess(android.os.Process.myPid()), 180L);
    }

    private static int countArchivedOnly(Context ctx) {
        HashSet<Long> active = new HashSet<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig cfg = UserConfig.getInstance(a);
            cfg.loadConfig();
            if (cfg.isClientActivated()) {
                long uid = cfg.getCurrentUser() != null ? cfg.getCurrentUser().id : cfg.getClientUserId();
                if (uid > 0) active.add(uid);
            }
        }
        int c = 0;
        for (ColgramAccountManager.VaultEntry e : ColgramAccountManager.listVaultedAccounts(ctx)) {
            if (e.userId <= 0 || !active.contains(e.userId)) c++;
        }
        return c;
    }
}

package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.colgram.core.ColgramBuildFlags;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.AvatarsDrawable;
import org.telegram.ui.Components.AvatarsImageView;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.MessagePrivateSeenView;

import java.util.ArrayList;

/**
 * Authentic Telegram 12.x «Просмотрено» BottomSheet over ColgramReadReceiptsHelper + native
 * MessageSeenView.UserCell rows, overlapping AvatarsImageView, and FlickerLoadingView shimmer.
 * Used where Telegram provides no native swipeback popup (ActionMode eye icon & PhotoViewer menu),
 * guaranteeing identical eligibility, counts, viewers, badges, and DM read-date handling.
 */
public final class ColgramMessageSeenSheet {

    private ColgramMessageSeenSheet() {}

    public static boolean canCheckSeen(int currentAccount, MessageObject message, TLRPC.Chat chat, TLRPC.User user) {
        return ColgramReadReceiptsHelper.canShowReadReceipts(currentAccount, message, chat, user);
    }

    public static boolean canCheckSeenForMessage(int currentAccount, MessageObject message) {
        return ColgramReadReceiptsHelper.canShowReadReceiptsForMessage(currentAccount, message);
    }

    public static void showFromPhotoViewer(
            Activity activity,
            int currentAccount,
            MessageObject message,
            BaseFragment parentFragment,
            Theme.ResourcesProvider resourcesProvider
    ) {
        if (activity == null || message == null) return;
        long dialogId = message.getDialogId();
        MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.Chat chat = dialogId < 0 ? mc.getChat(-dialogId) : null;
        TLRPC.User user = dialogId > 0 ? mc.getUser(dialogId) : null;
        show(activity, parentFragment, currentAccount, message, chat, user, resourcesProvider);
    }

    public static void show(
            BaseFragment parentFragment,
            int currentAccount,
            MessageObject message,
            TLRPC.Chat chat,
            TLRPC.User user,
            Theme.ResourcesProvider resourcesProvider
    ) {
        if (parentFragment == null) return;
        Activity act = parentFragment.getParentActivity();
        if (act == null) return;
        show(act, parentFragment, currentAccount, message, chat, user, resourcesProvider);
    }

    public static void show(
            Activity act,
            BaseFragment parentFragment,
            int currentAccount,
            MessageObject message,
            TLRPC.Chat chat,
            TLRPC.User user,
            Theme.ResourcesProvider resourcesProvider
    ) {
        if (act == null || act.isFinishing() || act.isDestroyed() || message == null
                || !canCheckSeen(currentAccount, message, chat, user)) {
            return;
        }
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourcesProvider);
        final int cTextPrimary = pal.textPrimary;
        final int cTextSecondary = pal.textSecondary;
        final int cAccent = pal.accentPrimary;
        int surfaceColor = Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider);
        if ((surfaceColor >>> 24) < 0xE0) {
            surfaceColor = pal.cardSurface;
        }
        final int cCard = surfaceColor;
        int dividerColor = Theme.getColor(Theme.key_divider, resourcesProvider);
        if (dividerColor == 0) {
            dividerColor = pal.borderSubtle;
        }
        final int cDivider = dividerColor;

        final boolean isRound = message.isRoundVideo();
        final boolean isVoice = message.isVoice();
        final boolean isPlayedMedia = isRound || isVoice;

        LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        final BottomSheet sheet = ColgramMenuChrome.createTelegramSheet(act, resourcesProvider, false, root);

        // Authentic Telegram 12.x «Просмотрено» Header with gradient icon squircle + overlapping avatars + close button
        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout iconWrap = ColgramMenuChrome.createIconBadge(
                act,
                isPlayedMedia ? R.drawable.msg_played : R.drawable.msg_seen,
                ColgramMenuChrome.COLOR_BLUE
        );
        header.addView(iconWrap, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

        LinearLayout titleCol = new LinearLayout(act);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        final TextView titleTv = new TextView(act);
        titleTv.setText(isPlayedMedia ? "Прослушано" : "Просмотрено");
        titleTv.setTextColor(cTextPrimary);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18.5f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setMaxLines(1);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(titleTv);

        final TextView subTv = new TextView(act);
        String peerName = chat != null
                ? (chat.title != null ? chat.title : "")
                : (user != null ? ContactsController.formatName(user) : "");
        final int reactTotal = countMessageReactions(message);
        if (reactTotal > 0) {
            peerName = TextUtils.isEmpty(peerName)
                    ? LocaleController.formatPluralString("ReactionsCount", reactTotal)
                    : (peerName + " · " + LocaleController.formatPluralString("ReactionsCount", reactTotal));
        }
        subTv.setText(peerName);
        subTv.setTextColor(cTextSecondary);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        subTv.setMaxLines(1);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));
        header.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        final AvatarsImageView headerAvatars = new AvatarsImageView(act, false);
        headerAvatars.setStyle(AvatarsDrawable.STYLE_MESSAGE_SEEN);
        headerAvatars.setAvatarsTextSize(dp(22));
        headerAvatars.setAlpha(0f);
        headerAvatars.setVisibility(View.GONE);
        header.addView(headerAvatars, LayoutHelper.createLinear(24 + 12 + 12 + 8, 32, Gravity.CENTER_VERTICAL, 6, 0, 4, 0));

        ImageView closeBtn = ColgramMenuChrome.makeSheetCloseButton(act, pal, sheet::dismiss);
        header.addView(closeBtn, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 4, 0, 0, 0));

        root.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

        final int[] reqIds = new int[]{0};

        if (chat == null) {
            showPrivateSheet(act, parentFragment, sheet, root, reqIds, currentAccount, message, user,
                    cTextPrimary, cTextSecondary, cCard, cAccent, pal, resourcesProvider);
            return;
        }

        final LinearLayout listContainer = new LinearLayout(act);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setPadding(0, dp(4), 0, dp(4));
        listContainer.setBackground(ColgramUiKit.makeRoundedBg(cCard, 16f, 0, 0f));
        if (Build.VERSION.SDK_INT >= 21) {
            listContainer.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(16));
                }
            });
            listContainer.setClipToOutline(true);
        }

        addShimmerPlaceholder(act, listContainer, resourcesProvider);

        final int maxH = Math.min(dp(400), (int) (AndroidUtilities.displaySize.y * 0.54f));
        ScrollView scroll = new ScrollView(act) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int hMode = View.MeasureSpec.getMode(heightMeasureSpec);
                int hSize = View.MeasureSpec.getSize(heightMeasureSpec);
                int cappedSpec = (hMode == View.MeasureSpec.UNSPECIFIED)
                        ? View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
                        : View.MeasureSpec.makeMeasureSpec(Math.min(hSize, maxH), hMode);
                super.onMeasure(widthMeasureSpec, cappedSpec);
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.addView(listContainer, new FrameLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView footerHint = new TextView(act);
        footerHint.setText(AndroidUtilities.replaceTags(LocaleController.getString(R.string.MessageSeenTooltipMessage)));
        footerHint.setTextColor(cTextSecondary);
        footerHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        footerHint.setLineSpacing(dp(2), 1.0f);
        footerHint.setPadding(dp(4), dp(2), dp(4), dp(2));
        root.addView(footerHint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!presentModalSheet(sheet, currentAccount, reqIds)) {
            return;
        }

        reqIds[0] = ColgramReadReceiptsHelper.loadGroupReadParticipants(currentAccount, message, chat, false, res -> {
            reqIds[0] = 0;
            if (sheet.isDismissed() || act.isFinishing() || act.isDestroyed()) return;
            if (res == null || res.errorText != null) {
                String msgText;
                if (res != null && res.errorText != null && res.errorText.contains("MESSAGE_ID_INVALID")) {
                    msgText = "Список просмотров недоступен для этого сообщения.";
                } else {
                    msgText = "Пока никто не посмотрел или список просмотров недоступен в этом чате.";
                }
                renderEmpty(act, listContainer, msgText, cTextSecondary);
                return;
            }
            ArrayList<ColgramReadReceiptsHelper.ViewerEntry> entries = res.viewers;
            final String safeChatTitle = chat.title != null ? chat.title : "";
            if (entries == null || entries.isEmpty()) {
                titleTv.setText(LocaleController.getString(R.string.NobodyViewed));
                headerAvatars.setVisibility(View.GONE);
                renderEmpty(act, listContainer,
                        LocaleController.getString(R.string.NobodyViewed),
                        cTextSecondary);
                String zeroSub = safeChatTitle;
                if (reactTotal > 0) {
                    zeroSub = TextUtils.isEmpty(zeroSub)
                            ? LocaleController.formatPluralString("ReactionsCount", reactTotal)
                            : (zeroSub + " · " + LocaleController.formatPluralString("ReactionsCount", reactTotal));
                }
                subTv.setText(zeroSub);
                return;
            }

            // Authentic Telegram header count & overlapping avatars transition
            titleTv.setText(LocaleController.formatPluralString(
                    isPlayedMedia ? "MessagePlayed" : "MessageSeen", entries.size()));
            String seenSub = safeChatTitle;
            if (reactTotal > 0) {
                seenSub = TextUtils.isEmpty(seenSub)
                        ? LocaleController.formatPluralString("ReactionsCount", reactTotal)
                        : (seenSub + " · " + LocaleController.formatPluralString("ReactionsCount", reactTotal));
            }
            subTv.setText(seenSub);

            int avatarCount = Math.min(3, entries.size());
            for (int i = 0; i < 3; i++) {
                if (i < avatarCount && entries.get(i) != null) {
                    headerAvatars.setObject(i, currentAccount, entries.get(i).obj);
                } else {
                    headerAvatars.setObject(i, currentAccount, null);
                }
            }
            if (avatarCount == 1) {
                headerAvatars.setTranslationX(dp(24));
            } else if (avatarCount == 2) {
                headerAvatars.setTranslationX(dp(12));
            } else {
                headerAvatars.setTranslationX(0);
            }
            headerAvatars.commitTransition(false);
            headerAvatars.setVisibility(View.VISIBLE);
            headerAvatars.animate()
                    .alpha(1f)
                    .setDuration(220)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                    .start();

            listContainer.removeAllViews();
            int selectorColor = Theme.getColor(Theme.key_listSelector, resourcesProvider);
            for (int i = 0; i < entries.size(); i++) {
                ColgramReadReceiptsHelper.ViewerEntry entry = entries.get(i);
                if (entry == null) {
                    continue;
                }
                MessageSeenView.UserCell row = new MessageSeenView.UserCell(act, resourcesProvider);
                row.setCurrentAccount(currentAccount);
                row.setMinimumHeight(dp(50));
                row.setBackground(Theme.createSelectorDrawable(selectorColor, Theme.RIPPLE_MASK_ALL));
                row.setPadding(dp(6), 0, dp(6), 0);
                row.setUser(entry.obj, entry.date, false);
                if (row.nameView != null) {
                    row.nameView.setEllipsizeByGradient(false);
                    row.nameView.setTextColor(cTextPrimary);
                    row.nameView.setVisibility(View.VISIBLE);
                    row.nameView.setAlpha(1f);
                    if (TextUtils.isEmpty(row.nameView.getText())) {
                        String fallbackName = entry.obj != null ? ContactsController.formatName(entry.obj) : "";
                        if (TextUtils.isEmpty(fallbackName)) {
                            fallbackName = entry.peerId > 0 ? ("Пользователь #" + entry.peerId) : ("Чат #" + (-entry.peerId));
                        }
                        row.nameView.setText(fallbackName);
                    }
                    row.nameView.requestLayout();
                    row.nameView.invalidate();
                }
                if (row.readView != null) {
                    row.readView.setTextColor(cTextSecondary);
                }
                final long peerId = entry.peerId;
                row.setOnClickListener(v -> {
                    if (parentFragment == null || parentFragment.isFinishing() || parentFragment.getParentLayout() == null) {
                        return;
                    }
                    sheet.dismiss();
                    Bundle args = new Bundle();
                    if (peerId > 0) {
                        args.putLong("user_id", peerId);
                    } else if (peerId < 0) {
                        args.putLong("chat_id", -peerId);
                    } else {
                        return;
                    }
                    parentFragment.presentFragment(new ProfileActivity(args));
                });
                listContainer.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 50));
                if (i < entries.size() - 1) {
                    View div = new View(act);
                    div.setBackgroundColor(cDivider);
                    listContainer.addView(div, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 61, 0, 12, 0));
                }
            }
            listContainer.setAlpha(1f);
        });
    }

    private static void showPrivateSheet(
            Activity act,
            BaseFragment parentFragment,
            BottomSheet sheet,
            LinearLayout root,
            int[] reqIds,
            int currentAccount,
            MessageObject message,
            TLRPC.User user,
            int cTextPrimary,
            int cTextSecondary,
            int cCard,
            int cAccent,
            ColgramAeroStyler.Palette pal,
            Theme.ResourcesProvider resourcesProvider) {
        final boolean isPlayedMedia = message.isRoundVideo() || message.isVoice();

        final LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(ColgramUiKit.makeRoundedBg(cCard, 16f, 0, 0f));

        // Authentic Telegram recipient circular avatar
        BackupImageView avatarView = new BackupImageView(act);
        avatarView.setRoundRadius(dp(20));
        AvatarDrawable avatarDrawable = new AvatarDrawable();
        if (user != null) {
            avatarDrawable.setInfo(currentAccount, user);
            ImageLocation loc = ImageLocation.getForUserOrChat(currentAccount, user, ImageLocation.TYPE_SMALL);
            avatarView.setImage(loc, "50_50", avatarDrawable, user);
        }
        card.addView(avatarView, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

        LinearLayout infoCol = new LinearLayout(act);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        card.addView(infoCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView nameTv = new TextView(act);
        nameTv.setText(user != null ? ContactsController.formatName(user) : "Собеседник");
        nameTv.setTextColor(cTextPrimary);
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        nameTv.setTypeface(AndroidUtilities.bold());
        nameTv.setMaxLines(1);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        infoCol.addView(nameTv);

        FrameLayout statusHost = new FrameLayout(act);
        infoCol.addView(statusHost, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

        final FlickerLoadingView shimmer = new FlickerLoadingView(act, resourcesProvider);
        shimmer.setColors(Theme.key_windowBackgroundWhite, Theme.key_listSelector, -1);
        shimmer.setViewType(FlickerLoadingView.MESSAGE_SEEN_TYPE);
        shimmer.setIsSingleCell(true);
        statusHost.addView(shimmer, LayoutHelper.createFrame(136, 20, Gravity.LEFT | Gravity.CENTER_VERTICAL));

        final LinearLayout statusRow = new LinearLayout(act);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setAlpha(0f);
        statusHost.addView(statusRow, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL));

        ImageView checkIv = new ImageView(act);
        checkIv.setImageResource(isPlayedMedia ? R.drawable.msg_played : R.drawable.msg_seen);
        checkIv.setColorFilter(new PorterDuffColorFilter(cAccent, PorterDuff.Mode.SRC_IN));
        statusRow.addView(checkIv, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 0, 0, 5, 0));

        final TextView statusTv = new TextView(act);
        statusTv.setTextColor(cTextSecondary);
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        statusTv.setMaxLines(1);
        statusTv.setEllipsize(TextUtils.TruncateAt.END);
        statusRow.addView(statusTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        final TextView badgeTv = new TextView(act);
        badgeTv.setVisibility(View.GONE);
        badgeTv.setTextColor(cAccent);
        badgeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        badgeTv.setTypeface(AndroidUtilities.bold());
        badgeTv.setPadding(dp(10), dp(5), dp(10), dp(5));
        badgeTv.setBackground(ColgramUiKit.makeRoundedBg(Theme.multAlpha(cAccent, pal.dark ? 0x28 / 255f : 0.14f), 999f, 0, 0f));
        card.addView(badgeTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 8, 0, 0, 0));

        if (user != null && parentFragment != null) {
            avatarView.setOnClickListener(v -> {
                if (parentFragment.isFinishing() || parentFragment.getParentLayout() == null) return;
                sheet.dismiss();
                Bundle args = new Bundle();
                args.putLong("user_id", user.id);
                parentFragment.presentFragment(new ProfileActivity(args));
            });
        }

        root.addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        if (!presentModalSheet(sheet, currentAccount, reqIds)) {
            return;
        }

        Runnable[] fetch = new Runnable[1];
        fetch[0] = () -> reqIds[0] = ColgramReadReceiptsHelper.loadPrivateReadDate(
                currentAccount,
                message.getDialogId(),
                message.getId(),
                false,
                res -> {
                    reqIds[0] = 0;
                    if (sheet.isDismissed() || act.isFinishing() || act.isDestroyed()) return;
                    shimmer.animate().alpha(0f).setDuration(200)
                            .withEndAction(() -> shimmer.setVisibility(View.GONE)).start();
                    String text = ColgramReadReceiptsHelper.formatPrivateStatusText(res);
                    statusTv.setText(text);
                    boolean isOk = res != null && res.status == ColgramReadReceiptsHelper.PrivateSeenResult.STATUS_OK;
                    statusTv.setTextColor(isOk ? cTextPrimary : cTextSecondary);
                    checkIv.setColorFilter(new PorterDuffColorFilter(isOk ? cAccent : cTextSecondary, PorterDuff.Mode.SRC_IN));
                    statusRow.animate().alpha(1f).setDuration(260)
                            .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT).start();

                    if (res != null && res.status == ColgramReadReceiptsHelper.PrivateSeenResult.STATUS_YOUR_PRIVACY_RESTRICTED) {
                        badgeTv.setText(LocaleController.getString(R.string.PmReadShowWhen));
                        badgeTv.setVisibility(View.VISIBLE);
                        View.OnClickListener openUnlock = v -> {
                            if (sheet.isDismissed() || act.isFinishing() || act.isDestroyed()) return;
                            try {
                                MessagePrivateSeenView.showSheet(
                                        act, currentAccount, message.getDialogId(), false,
                                        sheet::dismiss,
                                        () -> {
                                            if (sheet.isDismissed() || act.isFinishing() || act.isDestroyed()) return;
                                            ColgramReadReceiptsHelper.invalidateMessage(currentAccount, message.getDialogId(), message.getId());
                                            shimmer.setVisibility(View.VISIBLE);
                                            shimmer.setAlpha(1f);
                                            statusRow.setAlpha(0f);
                                            badgeTv.setVisibility(View.GONE);
                                            fetch[0].run();
                                        },
                                        resourcesProvider);
                            } catch (Throwable ignored) {}
                        };
                        badgeTv.setOnClickListener(openUnlock);
                        card.setOnClickListener(openUnlock);
                    } else {
                        badgeTv.setVisibility(View.GONE);
                        card.setOnClickListener(user != null && parentFragment != null ? v -> {
                            if (parentFragment.isFinishing() || parentFragment.getParentLayout() == null) return;
                            sheet.dismiss();
                            Bundle args = new Bundle();
                            args.putLong("user_id", user.id);
                            parentFragment.presentFragment(new ProfileActivity(args));
                        } : null);
                        if (res != null && res.status == ColgramReadReceiptsHelper.PrivateSeenResult.STATUS_ERROR && res.rawError != null) {
                            try {
                                BulletinFactory.of(Bulletin.BulletinWindow.make(act), resourcesProvider).showForError(res.rawError);
                            } catch (Throwable ignored) {}
                        }
                    }
                });
        fetch[0].run();
    }

    private static boolean presentModalSheet(BottomSheet sheet, int currentAccount, int[] reqIds) {
        if (ColgramBuildFlags.KOLITI_ENABLED) {
            ColgramGlobalOrbController.pushModalSuppression();
        }
        sheet.setOnDismissListener(d -> {
            if (ColgramBuildFlags.KOLITI_ENABLED) {
                ColgramGlobalOrbController.popModalSuppression();
            }
            if (reqIds != null && reqIds[0] != 0) {
                ConnectionsManager.getInstance(currentAccount).cancelRequest(reqIds[0], true);
                reqIds[0] = 0;
            }
        });
        try {
            sheet.show();
            return true;
        } catch (Throwable ignored) {
            if (ColgramBuildFlags.KOLITI_ENABLED) {
                ColgramGlobalOrbController.popModalSuppression();
            }
            return false;
        }
    }

    private static int countMessageReactions(MessageObject message) {
        if (message == null || message.messageOwner == null
                || message.messageOwner.reactions == null
                || message.messageOwner.reactions.results == null) {
            return 0;
        }
        int total = 0;
        for (int i = 0; i < message.messageOwner.reactions.results.size(); i++) {
            TLRPC.ReactionCount rc = message.messageOwner.reactions.results.get(i);
            if (rc != null && rc.count > 0) {
                total += rc.count;
            }
        }
        return total;
    }

    private static void addShimmerPlaceholder(Context ctx, LinearLayout container, Theme.ResourcesProvider rp) {
        FlickerLoadingView flicker = new FlickerLoadingView(ctx, rp);
        flicker.setColors(Theme.key_windowBackgroundWhite, Theme.key_listSelector, -1);
        flicker.setViewType(FlickerLoadingView.REACTED_TYPE);
        flicker.setIsSingleCell(false);
        flicker.setItemsCount(3);
        container.addView(flicker, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 152, 6, 4, 6, 4));
    }

    private static void renderEmpty(Context ctx, LinearLayout container, String msg, int color) {
        container.removeAllViews();
        TextView tv = new TextView(ctx);
        tv.setText(msg);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(16), dp(22), dp(16), dp(22));
        container.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }
}

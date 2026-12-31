package org.telegram.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StrikethroughSpan;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.colgram.core.ColgramBuildFlags;
import org.json.JSONArray;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.LayoutHelper;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ColgramEditHistorySheet — Unified, sleek chronological timeline viewer for message text/caption
 * revisions AND replaced photos/videos/files.
 */
public class ColgramEditHistorySheet {

    private static final ThreadLocal<SimpleDateFormat> DATE_FORMAT = new ThreadLocal<SimpleDateFormat>() {
        @Override
        protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("dd.MM.yyyy · HH:mm:ss", Locale.getDefault());
        }
    };
    private static final ExecutorService THUMB_EXEC = Executors.newFixedThreadPool(2);

    private static final class TimelineItem {
        final long timestamp;
        final boolean isMedia;
        final org.colgram.core.ColgramDatabase.MessageEditEntry textEntry;
        final org.colgram.core.ColgramDatabase.MediaRevision mediaEntry;
        final int seqNumber;

        TimelineItem(long timestamp, org.colgram.core.ColgramDatabase.MessageEditEntry textEntry, int seqNumber) {
            this.timestamp = timestamp;
            this.isMedia = false;
            this.textEntry = textEntry;
            this.mediaEntry = null;
            this.seqNumber = seqNumber;
        }

        TimelineItem(long timestamp, org.colgram.core.ColgramDatabase.MediaRevision mediaEntry, int seqNumber) {
            this.timestamp = timestamp;
            this.isMedia = true;
            this.textEntry = null;
            this.mediaEntry = mediaEntry;
            this.seqNumber = seqNumber;
        }
    }

    public static void show(final Context context, final long dialogId, final int messageId) {
        show(context, dialogId, messageId, null, null, null, false);
    }

    public static void show(final Context context, final int account, final long dialogId, final int messageId) {
        show(context, account, dialogId, messageId, null, null, null, false);
    }

    public static void show(final Context context, final long dialogId, final int messageId,
                            final String currentText, final String currentMediaPath, final boolean currentIsVideo) {
        show(context, dialogId, messageId, currentText, null, currentMediaPath, currentIsVideo);
    }

    public static void show(final Context context, final long dialogId, final int messageId,
                            final String currentText, final ArrayList<TLRPC.MessageEntity> currentEntities,
                            final String currentMediaPath, final boolean currentIsVideo) {
        show(context, UserConfig.selectedAccount, dialogId, messageId,
                currentText, currentEntities, currentMediaPath, currentIsVideo);
    }

    public static void show(final Context context, final int account, final long dialogId, final int messageId,
                            final String currentText, final ArrayList<TLRPC.MessageEntity> currentEntities,
                            final String currentMediaPath, final boolean currentIsVideo) {
        if (context == null) return;
        final int safeAccount = (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT)
                ? account : UserConfig.selectedAccount;
        final android.app.Activity act = AndroidUtilities.findActivity(context);
        if (act == null || act.isFinishing() || act.isDestroyed()) return;

        final boolean isRu = LocaleController.getInstance().getCurrentLocaleInfo() != null
                && "ru".equalsIgnoreCase(LocaleController.getInstance().getCurrentLocaleInfo().shortName);
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        final boolean dark = pal.dark;

        final boolean hasCurrentText = !TextUtils.isEmpty(currentText);

        final int cardBg = pal.cardSurface;
        int nativeOutBubble = Theme.getColor(Theme.key_chat_outBubble);
        final int currentCardBg = dark
                ? pal.cardElevated
                : (nativeOutBubble != 0 ? nativeOutBubble : 0xFFEFF8FF);
        final int cardStroke = ColgramUiKit.withAlpha(pal.textPrimary, dark ? 0x14 : 0x0C);
        final int textPrimary = pal.textPrimary;
        final int textSecondary = pal.textSecondary;
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton);
        if (accent == 0) {
            accent = pal.accentPrimary;
        }
        final int accentColor = pal.cyber ? pal.accentPrimary : accent;

        final boolean[] allowHandleDismiss = {false};
        final BottomSheet sheet = new BottomSheet(act, false) {
            @Override
            protected boolean canDismissWithSwipe() {
                return allowHandleDismiss[0];
            }
        };

        final LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(18));
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        // Top handle zone (exclusive swipe-to-dismiss trigger)
        FrameLayout handleZone = new FrameLayout(act);
        handleZone.setPadding(0, dp(4), 0, dp(10));
        handleZone.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) allowHandleDismiss[0] = true;
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) allowHandleDismiss[0] = false;
            return false;
        });
        handleZone.addView(ColgramUiKit.makeDragHandle(act, pal),
                LayoutHelper.createFrame(ColgramUiKit.HANDLE_WIDTH_DP, ColgramUiKit.HANDLE_HEIGHT_DP, Gravity.CENTER));
        root.addView(handleZone, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Header row: Telegram 12.x vibrant gradient icon tile + title + close button
        LinearLayout headerRow = new LinearLayout(act);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        FrameLayout headerIcon = ColgramMenuChrome.createIconBadge(act, R.drawable.msg_edit, ColgramMenuChrome.COLOR_BLUE);
        headerRow.addView(headerIcon, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

        LinearLayout titleCol = new LinearLayout(act);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        headerRow.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView titleView = new TextView(act);
        titleView.setText(isRu ? "История изменений" : "Edit History");
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19.5f);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(textPrimary);
        titleCol.addView(titleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        final TextView subtitleView = new TextView(act);
        subtitleView.setText(isRu ? "Загрузка истории…" : "Loading history…");
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        subtitleView.setTextColor(textSecondary);
        titleCol.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        ImageView closeBtn = ColgramMenuChrome.makeSheetCloseButton(act, pal, sheet::dismiss);
        headerRow.addView(closeBtn, LayoutHelper.createLinear(34, 34));

        final int maxScrollH = Math.max(dp(220), Math.min(dp(540), (int) (AndroidUtilities.displaySize.y * 0.66f)));
        final ScrollView scroll = new ScrollView(act) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int hSize = MeasureSpec.getSize(heightMeasureSpec);
                int capped = hSize > 0 ? Math.min(hSize, maxScrollH) : maxScrollH;
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST));
            }

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                allowHandleDismiss[0] = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return super.onInterceptTouchEvent(ev);
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                allowHandleDismiss[0] = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return super.onTouchEvent(ev);
            }
        };
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        final LinearLayout list = new LinearLayout(act);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, dp(2), 0, dp(8));
        scroll.addView(list, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        FlickerLoadingView shimmer = new FlickerLoadingView(act);
        shimmer.setViewType(FlickerLoadingView.DIALOG_CELL_TYPE);
        shimmer.setIsSingleCell(false);
        shimmer.setItemsCount(3);
        shimmer.setColors(Theme.key_dialogBackground, Theme.key_listSelector, -1);
        list.addView(shimmer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 196, 0, 6, 0, 6));

        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final java.util.concurrent.atomic.AtomicBoolean popped = new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable popOnce = () -> {
            if (ColgramBuildFlags.KOLITI_ENABLED && popped.compareAndSet(false, true)) {
                ColgramGlobalOrbController.popModalSuppression();
            }
        };
        if (ColgramBuildFlags.KOLITI_ENABLED) {
            root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {}

                @Override
                public void onViewDetachedFromWindow(View v) {
                    popOnce.run();
                }
            });
            ColgramGlobalOrbController.pushModalSuppression();
            sheet.setOnDismissListener(d -> popOnce.run());
        }
        sheet.setCustomView(root);
        try {
            sheet.show();
        } catch (Throwable showErr) {
            popOnce.run();
            return;
        }

        final Runnable[] reloadTimeline = new Runnable[1];
        reloadTimeline[0] = () -> THUMB_EXEC.execute(() -> {
            final List<org.colgram.core.ColgramDatabase.MessageEditEntry> history =
                    org.colgram.core.ColgramHookHandler.getEditHistory(safeAccount, dialogId, messageId);
            final List<org.colgram.core.ColgramDatabase.MediaRevision> mediaRevisions =
                    org.colgram.core.ColgramHookHandler.getMediaRevisions(safeAccount, dialogId, messageId);
            final boolean hasCurrentMedia = !TextUtils.isEmpty(currentMediaPath) && new File(currentMediaPath).isFile();

            AndroidUtilities.runOnUIThread(() -> {
                if (sheet.isDismissed() || act.isFinishing() || act.isDestroyed()) {
                    return;
                }
                final boolean hasText = history != null && !history.isEmpty();
                final boolean hasMedia = mediaRevisions != null && !mediaRevisions.isEmpty();
                int totalSaved = (hasText ? history.size() : 0) + (hasMedia ? mediaRevisions.size() : 0);
                if (totalSaved == 0) {
                    subtitleView.setText(isRu ? "Предыдущих правок и замен медиа пока нет" : "No prior edits or replaced media saved");
                } else {
                    StringBuilder sb = new StringBuilder();
                    if (isRu) {
                        sb.append("Сохранено версий: ").append(totalSaved);
                        if (hasText) sb.append(" · текст: ").append(history.size());
                        if (hasMedia) sb.append(" · медиа: ").append(mediaRevisions.size());
                    } else {
                        sb.append("Saved revisions: ").append(totalSaved);
                        if (hasText) sb.append(" · text: ").append(history.size());
                        if (hasMedia) sb.append(" · media: ").append(mediaRevisions.size());
                    }
                    subtitleView.setText(sb.toString());
                }

                list.removeAllViews();
                int animIdx = 0;

                if (hasCurrentMedia || hasCurrentText) {
                    View curCard = buildCurrentVersionCard(
                            act, isRu, pal, currentText, currentEntities, currentMediaPath, currentIsVideo,
                            currentCardBg, accentColor, textPrimary, textSecondary);
                    animateCard(curCard, animIdx++);
                    list.addView(curCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));
                }

                if (!hasText && !hasMedia) {
                    TextView emptyCard = new TextView(act);
                    emptyCard.setText(isRu
                            ? "Как только текст, подпись или фото/видео этого сообщения будут изменены (даже несколько раз за секунду), все предыдущие версии появятся в этой ленте."
                            : "Whenever text, caption, photo, or video is edited (even multiple times per second), all prior versions will be preserved in this timeline.");
                    emptyCard.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                    emptyCard.setTextColor(textSecondary);
                    emptyCard.setGravity(Gravity.CENTER);
                    emptyCard.setPadding(dp(18), dp(20), dp(18), dp(20));
                    GradientDrawable emptyBg = new GradientDrawable();
                    emptyBg.setColor(cardBg);
                    emptyBg.setCornerRadius(dp(18));
                    emptyBg.setStroke(dp(1), cardStroke);
                    emptyCard.setBackground(emptyBg);
                    list.addView(emptyCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 6));
                } else {
                    List<TimelineItem> timeline = new ArrayList<>();
                    if (hasText) {
                        for (int i = 0; i < history.size(); i++) {
                            org.colgram.core.ColgramDatabase.MessageEditEntry e = history.get(i);
                            timeline.add(new TimelineItem(e.timestamp, e, i + 1));
                        }
                    }
                    if (hasMedia) {
                        for (int i = 0; i < mediaRevisions.size(); i++) {
                            org.colgram.core.ColgramDatabase.MediaRevision m = mediaRevisions.get(i);
                            timeline.add(new TimelineItem(m.timestamp, m, i + 1));
                        }
                    }
                    Collections.sort(timeline, (a, b) -> {
                        int cmp = Long.compare(b.timestamp, a.timestamp);
                        if (cmp != 0) return cmp;
                        return Integer.compare(b.seqNumber, a.seqNumber);
                    });

                    String newerTextCompare = hasCurrentText ? currentText.trim() : null;
                    for (int i = 0; i < timeline.size(); i++) {
                        TimelineItem item = timeline.get(i);
                        View card;
                        if (item.isMedia) {
                            card = buildMediaCard(act, safeAccount, dialogId, messageId, isRu, pal, item.mediaEntry, item.seqNumber,
                                    cardBg, cardStroke, textPrimary, textSecondary, accentColor, reloadTimeline[0]);
                        } else {
                            String label = item.seqNumber == 1
                                    ? (isRu ? "Оригинал #1" : "Original #1")
                                    : ((isRu ? "Версия #" : "Edit #") + item.seqNumber);
                            card = buildTextCard(act, isRu, pal, item.textEntry, label, newerTextCompare,
                                    cardBg, cardStroke, textPrimary, textSecondary, accentColor);
                            newerTextCompare = item.textEntry.text == null ? null : item.textEntry.text.trim();
                        }
                        View rowWithRail = wrapWithTimelineRail(act, card, i == timeline.size() - 1,
                                item.isMedia ? pal.semanticCyan : accentColor, pal.borderSubtle);
                        animateCard(rowWithRail, animIdx++);
                        list.addView(rowWithRail, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
                    }
                }
            });
        });
        reloadTimeline[0].run();
    }

    private static View wrapWithTimelineRail(Context ctx, View card, boolean isLast, int dotColor, int lineColor) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout rail = new LinearLayout(ctx);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setGravity(Gravity.CENTER_HORIZONTAL);
        rail.setPadding(0, dp(14), 0, 0);

        View dot = new View(ctx);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(dotColor);
        dot.setBackground(dotBg);
        rail.addView(dot, LayoutHelper.createLinear(9, 9));

        if (!isLast) {
            View line = new View(ctx);
            line.setBackgroundColor(lineColor);
            rail.addView(line, LayoutHelper.createLinear(2, LayoutHelper.MATCH_PARENT, 0, 5, 0, 0));
        }

        row.addView(rail, LayoutHelper.createLinear(18, LayoutHelper.MATCH_PARENT, 0, 0, 8, 0));
        row.addView(card, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        return row;
    }

    private static View buildCurrentVersionCard(
            final Context context,
            final boolean isRu,
            final ColgramAeroStyler.Palette pal,
            final String currentText,
            final ArrayList<TLRPC.MessageEntity> currentEntities,
            final String currentMediaPath,
            final boolean currentIsVideo,
            int bgColor,
            int accentColor,
            int textPrimary,
            int textSecondary
    ) {
        final boolean dark = pal.dark;
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        float rBig = dp(18);
        float rTail = dp(6);
        bg.setCornerRadii(new float[]{rBig, rBig, rBig, rBig, rTail, rTail, rBig, rBig});
        bg.setStroke(Math.max(1, dp(0.75f)), (accentColor & 0x00FFFFFF) | (dark ? 0x38000000 : 0x2A000000));
        card.setBackground(bg);

        LinearLayout topRow = new LinearLayout(context);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView badge = new TextView(context);
        badge.setText(isRu ? "ТЕКУЩАЯ ВЕРСИЯ" : "CURRENT");
        badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
        badge.setTypeface(AndroidUtilities.bold());
        badge.setTextColor(org.colgram.core.ColgramThemePolicy.contrastInkOn(accentColor));
        badge.setPadding(dp(9), dp(3), dp(9), dp(3));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(accentColor);
        badgeBg.setCornerRadius(dp(999));
        badge.setBackground(badgeBg);
        topRow.addView(badge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(currentMediaPath) && new File(currentMediaPath).isFile()) {
            View previewBox = buildAsyncMediaPreview(context, currentMediaPath, currentIsVideo, dark, 190,
                    () -> {
                        if (currentIsVideo) {
                            openExternalFile(context, currentMediaPath, "video/*", isRu);
                        } else {
                            showFullScreenImageDialog(context, currentMediaPath, isRu ? "Текущее фото" : "Current photo");
                        }
                    });
            card.addView(previewBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 190, 0, 0, 0, 8));
        }

        if (!TextUtils.isEmpty(currentText)) {
            AnimatedEmojiSpan.TextViewEmojis tv = new AnimatedEmojiSpan.TextViewEmojis(context);
            tv.setCacheType(AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            tv.setTextColor(textPrimary);
            tv.setLineSpacing(dp(2.5f), 1.0f);
            tv.setTextIsSelectable(true);
            tv.setText(buildRichHistoryText(currentText, currentEntities, tv.getPaint().getFontMetricsInt(), null, dark));
            card.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        } else {
            TextView cap = new TextView(context);
            cap.setText(isRu ? "(без подписи)" : "(no caption)");
            cap.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            cap.setTextColor(textSecondary);
            card.addView(cap, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        return card;
    }

    private static View buildAsyncMediaPreview(Context context, String path, boolean isVideo, boolean dark, int heightDp, Runnable onClick) {
        FrameLayout box = new FrameLayout(context);
        GradientDrawable clipBg = new GradientDrawable();
        clipBg.setCornerRadius(dp(14));
        clipBg.setColor(dark ? 0xFF0E111A : 0xFFE2E8F0);
        box.setBackground(clipBg);
        box.setClipToOutline(true);

        final ImageView iv = new ImageView(context);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setAlpha(0f);
        box.addView(iv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        if (isVideo) {
            ImageView playBadge = new ImageView(context);
            playBadge.setImageResource(R.drawable.msg_round_play_m);
            playBadge.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            playBadge.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
            playBadge.setPadding(dp(10), dp(10), dp(10), dp(10));
            GradientDrawable pBg = new GradientDrawable();
            pBg.setShape(GradientDrawable.OVAL);
            pBg.setColor(0xA6000000);
            pBg.setStroke(dp(1.2f), 0x80FFFFFF);
            playBadge.setBackground(pBg);
            box.addView(playBadge, LayoutHelper.createFrame(44, 44, Gravity.CENTER));
        }

        ColgramMenuChrome.attachSpringPress(box);
        box.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });

        THUMB_EXEC.execute(() -> {
            Bitmap bmp = isVideo ? decodeVideoThumb(path) : decodeSafePreview(path, 800);
            if (bmp != null) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (!box.isAttachedToWindow() || !iv.isAttachedToWindow()) {
                        if (!bmp.isRecycled()) bmp.recycle();
                        return;
                    }
                    iv.setImageBitmap(bmp);
                    if (ColgramMenuChrome.canRunRichMotion(context)) {
                        iv.animate().alpha(1f).setDuration(180L).start();
                    } else {
                        iv.setAlpha(1f);
                    }
                });
            }
        });
        return box;
    }

    private static View buildTextCard(
            final Context context,
            final boolean isRu,
            final ColgramAeroStyler.Palette pal,
            final org.colgram.core.ColgramDatabase.MessageEditEntry entry,
            final String label,
            final String newerCompareText,
            int cardBg,
            int cardStroke,
            int textPrimary,
            int textSecondary,
            int accentColor
    ) {
        final boolean dark = pal.dark;
        final LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cardBg);
        float rBig = dp(18);
        float rTail = dp(6);
        bg.setCornerRadii(new float[]{rBig, rBig, rBig, rBig, rBig, rBig, rTail, rTail});
        bg.setStroke(1, cardStroke);
        card.setBackground(bg);

        LinearLayout topRow = new LinearLayout(context);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView badge = new TextView(context);
        badge.setText(label);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
        badge.setTypeface(AndroidUtilities.bold());
        badge.setTextColor(accentColor);
        badge.setSingleLine(true);
        badge.setPadding(dp(8), dp(2.5f), dp(8), dp(2.5f));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor((accentColor & 0x00FFFFFF) | 0x20000000);
        badgeBg.setCornerRadius(dp(999));
        badge.setBackground(badgeBg);
        topRow.addView(badge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));

        TextView timeTv = new TextView(context);
        timeTv.setText(formatTs(entry.timestamp));
        timeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        timeTv.setTextColor(textSecondary);
        timeTv.setMaxLines(1);
        timeTv.setEllipsize(TextUtils.TruncateAt.END);
        topRow.addView(timeTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));

        final String rawText = entry.text == null ? "" : entry.text.trim();
        if (!rawText.isEmpty()) {
            TextView copyBtn = new TextView(context);
            copyBtn.setText(isRu ? "Копировать" : "Copy");
            copyBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            copyBtn.setTypeface(AndroidUtilities.bold());
            copyBtn.setTextColor(accentColor);
            copyBtn.setSingleLine(true);
            copyBtn.setPadding(dp(9), dp(3.5f), dp(9), dp(3.5f));
            ColgramMenuChrome.attachTactileFeedback(copyBtn, 999,
                    pal.chipSurface, 0, Theme.getColor(Theme.key_listSelector));
            copyBtn.setOnClickListener(v -> {
                try {
                    ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("colgram_edit", rawText));
                    ColgramUiKit.showNotice(context, isRu ? "Скопировано" : "Copied", false);
                } catch (Throwable ignored) {}
            });
            topRow.addView(copyBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        }

        final AnimatedEmojiSpan.TextViewEmojis body = new AnimatedEmojiSpan.TextViewEmojis(context);
        body.setCacheType(AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES);
        body.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        body.setLineSpacing(dp(2.5f), 1.0f);
        body.setTextIsSelectable(true);
        final String exactRaw = entry.text == null ? "" : entry.text;
        if (rawText.isEmpty()) {
            body.setText(isRu ? "(текст удалён)" : "(text removed)");
            body.setTypeface(Typeface.create("sans-serif", Typeface.ITALIC));
            body.setTextColor(textSecondary);
        } else {
            ArrayList<TLRPC.MessageEntity> parsedEnts = deserializeEntities(entry.entitiesJson);
            body.setTextColor(textPrimary);
            body.setText(buildRichHistoryText(exactRaw, parsedEnts, body.getPaint().getFontMetricsInt(), newerCompareText, dark));
        }
        card.addView(body, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        return card;
    }

    private static ArrayList<TLRPC.MessageEntity> deserializeEntities(String entitiesJson) {
        if (TextUtils.isEmpty(entitiesJson)) return null;
        try {
            JSONArray arr = new JSONArray(entitiesJson);
            ArrayList<Object> raw = org.colgram.core.ColgramBotSync.parseBotEntitiesToTl(arr, null);
            if (raw == null || raw.isEmpty()) return null;
            ArrayList<TLRPC.MessageEntity> out = new ArrayList<>(raw.size());
            for (int i = 0; i < raw.size(); i++) {
                if (raw.get(i) instanceof TLRPC.MessageEntity) {
                    out.add((TLRPC.MessageEntity) raw.get(i));
                }
            }
            return out.isEmpty() ? null : out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static CharSequence buildRichHistoryText(
            String exactText,
            ArrayList<TLRPC.MessageEntity> entities,
            Paint.FontMetricsInt fontMetrics,
            String newerCompareText,
            boolean dark
    ) {
        if (exactText == null) return "";
        SpannableStringBuilder ssb = new SpannableStringBuilder(exactText);
        if (entities != null && !entities.isEmpty()) {
            try {
                MessageObject.addEntitiesToText(ssb, entities, false, false, false, false);
            } catch (Throwable ignored) {}
        }
        CharSequence replaced = Emoji.replaceEmoji(ssb, fontMetrics, false);
        SpannableStringBuilder rich = replaced instanceof SpannableStringBuilder
                ? (SpannableStringBuilder) replaced
                : new SpannableStringBuilder(replaced);
        if (entities != null && !entities.isEmpty()) {
            try {
                MessageObject.replaceAnimatedEmoji(rich, entities, fontMetrics);
            } catch (Throwable ignored) {}
        }
        if (!TextUtils.isEmpty(newerCompareText) && !exactText.trim().equals(newerCompareText.trim())) {
            applyRemovedDiffSpans(rich, exactText, newerCompareText, dark);
        }
        return rich;
    }

    /** Highlights spans in the older revision that were changed or removed in the newer revision, preserving animated emoji. */
    private static void applyRemovedDiffSpans(SpannableStringBuilder ssb, String older, String newer, boolean dark) {
        try {
            int prefix = 0;
            int minLen = Math.min(older.length(), newer.length());
            while (prefix < minLen && older.charAt(prefix) == newer.charAt(prefix)) {
                prefix++;
            }
            int oldEnd = older.length();
            int newEnd = newer.length();
            while (oldEnd > prefix && newEnd > prefix && older.charAt(oldEnd - 1) == newer.charAt(newEnd - 1)) {
                oldEnd--;
                newEnd--;
            }
            int len = ssb.length();
            int clampedStart = Math.max(0, Math.min(prefix, len));
            int clampedEnd = Math.max(clampedStart, Math.min(oldEnd, len));
            if (clampedEnd > clampedStart) {
                int bg = dark ? 0x38EF4444 : 0x26DC2626;
                int fg = dark ? 0xFFFCA5A5 : 0xFFB91C1C;
                ssb.setSpan(new BackgroundColorSpan(bg), clampedStart, clampedEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ssb.setSpan(new ForegroundColorSpan(fg), clampedStart, clampedEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (clampedEnd - clampedStart < len) {
                    ssb.setSpan(new StrikethroughSpan(), clampedStart, clampedEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static View buildMediaCard(
            final Context context,
            final int account,
            final long dialogId,
            final int messageId,
            final boolean isRu,
            final ColgramAeroStyler.Palette pal,
            final org.colgram.core.ColgramDatabase.MediaRevision rev,
            final int revNum,
            int cardBg,
            int cardStroke,
            int textPrimary,
            int textSecondary,
            int accentColor,
            final Runnable reloadTimeline
    ) {
        final boolean dark = pal.dark;
        final LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cardBg);
        float rBig = dp(18);
        float rTail = dp(6);
        bg.setCornerRadii(new float[]{rBig, rBig, rBig, rBig, rBig, rBig, rTail, rTail});
        bg.setStroke(1, cardStroke);
        card.setBackground(bg);

        String kind;
        int kindColor;
        if (rev.isVideo()) {
            kind = (isRu ? "ВИДЕО #" : "VIDEO #") + revNum;
            kindColor = pal.semanticAmber;
        } else if (rev.isPhoto()) {
            kind = (isRu ? "ФОТО #" : "PHOTO #") + revNum;
            kindColor = pal.semanticCyan;
        } else {
            kind = (isRu ? "ФАЙЛ #" : "FILE #") + revNum;
            kindColor = pal.semanticEmerald;
        }

        LinearLayout headerRow = new LinearLayout(context);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(headerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView badge = new TextView(context);
        badge.setText(kind);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
        badge.setTypeface(AndroidUtilities.bold());
        badge.setTextColor(kindColor);
        badge.setSingleLine(true);
        badge.setPadding(dp(8), dp(2.5f), dp(8), dp(2.5f));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor((kindColor & 0x00FFFFFF) | 0x20000000);
        badgeBg.setCornerRadius(dp(999));
        badge.setBackground(badgeBg);
        headerRow.addView(badge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));

        TextView timeTv = new TextView(context);
        timeTv.setText(formatTs(rev.timestamp));
        timeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        timeTv.setTextColor(textSecondary);
        timeTv.setMaxLines(1);
        timeTv.setEllipsize(TextUtils.TruncateAt.END);
        headerRow.addView(timeTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        // Async non-blocking preview for BOTH photos AND video frames
        if (rev.isRetrievable() && (rev.isPhoto() || rev.isVideo())) {
            View preview = buildAsyncMediaPreview(context, rev.localPath, rev.isVideo(), dark, 200, () -> {
                if (rev.isVideo()) {
                    openExternalFile(context, rev.localPath, rev.mimeType != null ? rev.mimeType : "video/*", isRu);
                } else {
                    showFullScreenImageDialog(context, rev.localPath, rev.fileName);
                }
            });
            card.addView(preview, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 200, 0, 0, 0, 8));
        }

        if (!TextUtils.isEmpty(rev.fileName)) {
            TextView name = new TextView(context);
            name.setText(rev.fileName);
            name.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            name.setTextColor(textPrimary);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            card.addView(name, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));
        }

        StringBuilder mb = new StringBuilder();
        if (rev.fileSize > 0) mb.append(AndroidUtilities.formatFileSize(rev.fileSize));
        if (!TextUtils.isEmpty(rev.mimeType)) {
            if (mb.length() > 0) mb.append(" · ");
            mb.append(rev.mimeType);
        }
        if (mb.length() > 0) {
            TextView meta = new TextView(context);
            meta.setText(mb.toString());
            meta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            meta.setTextColor(textSecondary);
            card.addView(meta, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        final int onAccentInk = org.colgram.core.ColgramThemePolicy.contrastInkOn(accentColor);
        if (rev.isRetrievable()) {
            HorizontalScrollView btnScroll = new HorizontalScrollView(context);
            btnScroll.setHorizontalScrollBarEnabled(false);
            btnScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            LinearLayout btnRow = new LinearLayout(context);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnScroll.addView(btnRow, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
            card.addView(btnScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            if (rev.isPhoto()) {
                TextView previewBtn = makePillButton(context, isRu ? "Открыть фото" : "View photo", accentColor, onAccentInk);
                previewBtn.setOnClickListener(v -> showFullScreenImageDialog(context, rev.localPath, rev.fileName));
                btnRow.addView(previewBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
            }

            TextView saveBtn = makePillButton(context, isRu ? "Сохранить" : "Save",
                    dark ? 0xFF1E3A2F : 0xFFDCFCE7, pal.semanticEmerald);
            saveBtn.setOnClickListener(v -> saveRevisionToDevice(context, rev, isRu));
            btnRow.addView(saveBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));

            TextView openBtn = makePillButton(context, isRu ? "Открыть файл" : "Open file",
                    dark ? 0xFF23293A : 0xFFE5EAF2, textPrimary);
            openBtn.setOnClickListener(v -> openExternalFile(context, rev.localPath, rev.mimeType, isRu));
            btnRow.addView(openBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            if (rev.isPreviewThumbOnly() && rev.canDownloadFromTelegram()) {
                final TextView hdBtn = makePillButton(context, isRu ? "Скачать оригинал" : "Download HD", accentColor, onAccentInk);
                hdBtn.setOnClickListener(v -> downloadRevisionFromTelegram(
                        context, account, dialogId, messageId, rev, hdBtn, isRu, reloadTimeline));
                card.addView(hdBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
            }
        } else if (rev.canDownloadFromTelegram()) {
            TextView hint = new TextView(context);
            hint.setText(isRu ? "Локальная копия не была в кэше — доступно скачивание из Telegram"
                    : "Not cached locally yet — available to download from Telegram");
            hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            hint.setTextColor(textSecondary);
            card.addView(hint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            final TextView dlBtn = makePillButton(context, isRu ? "Скачать из Telegram" : "Download from Telegram", accentColor, onAccentInk);
            dlBtn.setOnClickListener(v -> downloadRevisionFromTelegram(
                    context, account, dialogId, messageId, rev, dlBtn, isRu, reloadTimeline));
            card.addView(dlBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        } else {
            TextView gone = new TextView(context);
            gone.setText(isRu ? "Файл не успел загрузиться в кэш до замены" : "File was not cached before replacement");
            gone.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            gone.setTextColor(textSecondary);
            card.addView(gone, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        }
        return card;
    }

    private static void saveRevisionToDevice(final Context context,
                                             final org.colgram.core.ColgramDatabase.MediaRevision rev,
                                             final boolean isRu) {
        if (context == null || rev == null || TextUtils.isEmpty(rev.localPath)) return;
        File f = new File(rev.localPath);
        if (!f.isFile()) {
            ColgramUiKit.showNotice(context, isRu ? "Файл больше недоступен" : "File no longer exists", true);
            return;
        }
        int saveType = rev.isVideo() ? 1 : (rev.isPhoto() ? 0 : 2);
        String name = !TextUtils.isEmpty(rev.fileName) ? rev.fileName : f.getName();
        String mime = !TextUtils.isEmpty(rev.mimeType) ? rev.mimeType : (rev.isPhoto() ? "image/jpeg" : (rev.isVideo() ? "video/mp4" : "application/octet-stream"));
        MediaController.saveFile(rev.localPath, context, saveType, name, mime, uri -> {
            if (uri != null) {
                ColgramUiKit.showNotice(context, isRu ? "Сохранено в галерею / Загрузки" : "Saved to Gallery / Downloads", false);
            } else {
                ColgramUiKit.showNotice(context, isRu ? "Не удалось сохранить файл" : "Failed to save file", true);
            }
        }, false);
    }

    private static void downloadRevisionFromTelegram(
            final Context context,
            final int accountArg,
            final long dialogId,
            final int messageId,
            final org.colgram.core.ColgramDatabase.MediaRevision rev,
            final TextView actionBtn,
            final boolean isRu,
            final Runnable reloadTimeline
    ) {
        if (context == null || rev == null || TextUtils.isEmpty(rev.mediaTlB64)) return;
        SerializedData sd = null;
        TLRPC.MessageMedia parsedMedia = null;
        try {
            byte[] raw = Base64.decode(rev.mediaTlB64, Base64.DEFAULT);
            sd = new SerializedData(raw);
            parsedMedia = TLRPC.MessageMedia.TLdeserialize(sd, sd.readInt32(false), false);
        } catch (Throwable t) {
            FileLog.e(t);
        } finally {
            if (sd != null) {
                try { sd.cleanup(); } catch (Throwable ignored) {}
            }
        }
        if (parsedMedia == null) {
            ColgramUiKit.showNotice(context, isRu ? "Не удалось прочитать метаданные медиа" : "Invalid media metadata", true);
            return;
        }
        final int account = (accountArg >= 0 && accountArg < UserConfig.MAX_ACCOUNT_COUNT)
                ? accountArg : UserConfig.selectedAccount;
        final FileLoader fl = FileLoader.getInstance(account);
        final TLRPC.MessageMedia media = parsedMedia;

        TLRPC.PhotoSize bestPhotoSize = null;
        String attachFileName = null;
        File existing = null;
        if (media.photo != null && media.photo.sizes != null) {
            bestPhotoSize = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.getPhotoSize(), false, null, true);
            if (bestPhotoSize == null && !media.photo.sizes.isEmpty()) {
                for (int i = media.photo.sizes.size() - 1; i >= 0; i--) {
                    TLRPC.PhotoSize ps = media.photo.sizes.get(i);
                    if (ps != null && !(ps instanceof TLRPC.TL_photoStrippedSize) && !(ps instanceof TLRPC.TL_photoPathSize)) {
                        bestPhotoSize = ps;
                        break;
                    }
                }
            }
            if (bestPhotoSize != null) {
                attachFileName = FileLoader.getAttachFileName(bestPhotoSize);
                File f1 = fl.getPathToAttach(bestPhotoSize, false);
                File f2 = fl.getPathToAttach(bestPhotoSize, true);
                if (f1 != null && f1.isFile() && f1.length() > 0) existing = f1;
                else if (f2 != null && f2.isFile() && f2.length() > 0) existing = f2;
            }
        } else if (media.document != null) {
            attachFileName = FileLoader.getAttachFileName(media.document);
            File f1 = fl.getPathToAttach(media.document, false);
            File f2 = fl.getPathToAttach(media.document, true);
            if (f1 != null && f1.isFile() && f1.length() > 0) existing = f1;
            else if (f2 != null && f2.isFile() && f2.length() > 0) existing = f2;
        }

        if (existing != null) {
            final String foundPath = existing.getAbsolutePath();
            final long foundLen = existing.length();
            THUMB_EXEC.execute(() -> {
                String sandbox = org.colgram.core.ColgramHookHandler.colgramCopyRevisionFile(foundPath, rev.fileName);
                if (sandbox != null) {
                    org.colgram.core.ColgramDatabase.getInstance(context.getApplicationContext())
                            .updateMediaRevisionLocalPath(account, dialogId, messageId, rev.remoteId, sandbox, foundLen);
                }
                AndroidUtilities.runOnUIThread(() -> {
                    if (reloadTimeline != null) reloadTimeline.run();
                });
            });
            return;
        }

        if (TextUtils.isEmpty(attachFileName)) {
            ColgramUiKit.showNotice(context, isRu ? " Telegram больше не отдаёт этот файл" : "File reference expired on Telegram", true);
            return;
        }

        if (actionBtn != null) {
            actionBtn.setEnabled(false);
            actionBtn.setText(isRu ? "Загрузка…" : "Downloading…");
        }

        final String expectedName = attachFileName;
        final TLRPC.PhotoSize targetPhotoSize = bestPhotoSize;
        final NotificationCenter nc = NotificationCenter.getInstance(account);
        final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
        final NotificationCenter.NotificationCenterDelegate[] holder = new NotificationCenter.NotificationCenterDelegate[1];
        final Runnable cleanupObserver = () -> {
            if (holder[0] != null) {
                nc.removeObserver(holder[0], NotificationCenter.fileLoaded);
                nc.removeObserver(holder[0], NotificationCenter.fileLoadFailed);
            }
        };
        holder[0] = (id, acc, args) -> {
            if (args == null || args.length == 0 || !(args[0] instanceof String)) return;
            String loadedName = (String) args[0];
            if (!expectedName.equals(loadedName)) return;
            if (!done.compareAndSet(false, true)) return;
            cleanupObserver.run();
            if (id == NotificationCenter.fileLoaded) {
                File f = null;
                if (targetPhotoSize != null) {
                    File f1 = fl.getPathToAttach(targetPhotoSize, false);
                    File f2 = fl.getPathToAttach(targetPhotoSize, true);
                    f = (f1 != null && f1.isFile() && f1.length() > 0) ? f1 : f2;
                } else if (media.document != null) {
                    File f1 = fl.getPathToAttach(media.document, false);
                    File f2 = fl.getPathToAttach(media.document, true);
                    f = (f1 != null && f1.isFile() && f1.length() > 0) ? f1 : f2;
                }
                final File resolved = f;
                if (resolved != null && resolved.isFile() && resolved.length() > 0) {
                    THUMB_EXEC.execute(() -> {
                        String sandbox = org.colgram.core.ColgramHookHandler.colgramCopyRevisionFile(
                                resolved.getAbsolutePath(), rev.fileName);
                        if (sandbox != null) {
                            org.colgram.core.ColgramDatabase.getInstance(context.getApplicationContext())
                                    .updateMediaRevisionLocalPath(account, dialogId, messageId, rev.remoteId, sandbox, resolved.length());
                        }
                        AndroidUtilities.runOnUIThread(() -> {
                            ColgramUiKit.showNotice(context, isRu ? "Медиа восстановлено из Telegram" : "Media restored from Telegram", false);
                            if (reloadTimeline != null) reloadTimeline.run();
                        });
                    });
                    return;
                }
            }
            if (actionBtn != null) {
                actionBtn.setEnabled(true);
                actionBtn.setText(isRu ? "Скачать из Telegram" : "Download from Telegram");
            }
            ColgramUiKit.showNotice(context, isRu ? "Не удалось скачать: ссылка устарела на сервере" : "Download failed: server file reference expired", true);
        };
        nc.addObserver(holder[0], NotificationCenter.fileLoaded);
        nc.addObserver(holder[0], NotificationCenter.fileLoadFailed);
        AndroidUtilities.runOnUIThread(() -> {
            if (done.compareAndSet(false, true)) {
                cleanupObserver.run();
                if (actionBtn != null) {
                    actionBtn.setEnabled(true);
                    actionBtn.setText(isRu ? "Скачать из Telegram" : "Download from Telegram");
                }
            }
        }, 25000L);

        if (targetPhotoSize != null && media.photo != null) {
            fl.loadFile(ImageLocation.getForPhoto(targetPhotoSize, media.photo), "colgram_hist", "jpg", FileLoader.PRIORITY_HIGH, 1);
        } else if (media.document != null) {
            fl.loadFile(media.document, "colgram_hist", FileLoader.PRIORITY_HIGH, 0);
        }
    }

    private static void openExternalFile(Context context, String localPath, String mimeType, boolean isRu) {
        try {
            File f = new File(localPath);
            if (!f.exists()) {
                ColgramUiKit.showNotice(context, isRu ? "Файл больше недоступен" : "File no longer exists", true);
                return;
            }
            Uri uri = androidx.core.content.FileProvider.getUriForFile(context,
                    context.getPackageName() + ".provider", f);
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, !TextUtils.isEmpty(mimeType) ? mimeType : "*/*");
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(view);
        } catch (Throwable t) {
            FileLog.e(t);
            ColgramUiKit.showNotice(context, isRu ? "Нет приложения для этого файла" : "No viewer found", true);
        }
    }

    private static void showFullScreenImageDialog(Context ctx, String path, String title) {
        final android.app.Activity act = AndroidUtilities.findActivity(ctx);
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final Context appCtx = act.getApplicationContext();
        THUMB_EXEC.execute(() -> {
            Bitmap bmp = decodeSafePreview(path, 1800);
            AndroidUtilities.runOnUIThread(() -> {
                if (bmp == null) {
                    ColgramUiKit.showNotice(appCtx, "Не удалось загрузить изображение", true);
                    return;
                }
                if (act.isFinishing() || act.isDestroyed()) {
                    if (!bmp.isRecycled()) bmp.recycle();
                    return;
                }
                ImageView iv = new ImageView(act);
                iv.setImageBitmap(bmp);
                iv.setAdjustViewBounds(true);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setPadding(dp(4), dp(4), dp(4), dp(4));
                iv.setClipToOutline(true);
                iv.setBackground(ColgramUiKit.makeRoundedBg(0, 14f, 0, 0f));
                try {
                    BottomSheet previewSheet = ColgramUiKit.showCustomViewSheet(
                            act, null, org.telegram.messenger.R.drawable.msg_photos,
                            TextUtils.isEmpty(title) ? "Сохранённое фото" : title,
                            null, iv, null, null, null, null, "Закрыть", false, false
                    );
                    if (previewSheet != null) {
                        ColgramUiKit.addOnDismissListener(previewSheet, d -> {
                            iv.setImageDrawable(null);
                            if (!bmp.isRecycled()) bmp.recycle();
                        });
                    } else if (!bmp.isRecycled()) {
                        bmp.recycle();
                    }
                } catch (Throwable ignored) {
                    if (!bmp.isRecycled()) bmp.recycle();
                }
            });
        });
    }

    private static Bitmap decodeVideoThumb(String path) {
        if (TextUtils.isEmpty(path)) return null;
        MediaMetadataRetriever mmr = null;
        try {
            mmr = new MediaMetadataRetriever();
            mmr.setDataSource(path);
            return mmr.getFrameAtTime(0);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (mmr != null) {
                try { mmr.release(); } catch (Throwable ignored) {}
            }
        }
    }

    private static Bitmap decodeSafePreview(String path, int maxSide) {
        if (TextUtils.isEmpty(path)) return null;
        try {
            File f = new File(path);
            if (!f.isFile() || f.length() == 0) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            int sample = 1;
            while (o.outWidth / sample > maxSide || o.outHeight / sample > maxSide) {
                sample *= 2;
            }
            BitmapFactory.Options d = new BitmapFactory.Options();
            d.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, d);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static TextView makePillButton(Context ctx, String label, int bgColor, int fgColor) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setTextColor(fgColor);
        tv.setPadding(dp(13), dp(7), dp(13), dp(7));
        ColgramMenuChrome.attachTactileFeedback(tv, 999, bgColor, 0, 0x26FFFFFF);
        return tv;
    }

    private static void animateCard(View v, int idx) {
        if (v == null) return;
        if (!ColgramMenuChrome.canRunRichMotion(v.getContext())) {
            v.animate().cancel();
            v.setAlpha(1f);
            v.setTranslationY(0f);
            return;
        }
        v.setAlpha(0f);
        v.setTranslationY(dp(8));
        v.animate().alpha(1f).translationY(0f).setStartDelay(Math.min(idx * 28L, 160L))
                .setDuration(190L).setInterpolator(new DecelerateInterpolator()).start();
    }

    private static String formatTs(long ts) {
        try {
            long ms = org.colgram.core.ColgramDatabase.normalizeEpochMillis(ts);
            SimpleDateFormat fmt = DATE_FORMAT.get();
            return fmt != null ? fmt.format(new Date(ms)) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private static int dp(float v) {
        return AndroidUtilities.dp(v);
    }
}

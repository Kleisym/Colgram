package org.telegram.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.SparseArray;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.OverScroller;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.graphics.ColorUtils;
import androidx.core.math.MathUtils;

import org.colgram.core.ColgramBottomBarPolicy;
import org.colgram.core.ColgramThemePolicy;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.blur3.BlurredBackgroundDrawableViewFactory;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.ui.Components.glass.GlassTabView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Runtime controller decoupling bottom-bar tab discovery, dynamic ViewPager projection,
 * multi-page dock paging, and adaptive sizing from MainTabsActivity.
 */
public final class ColgramBottomBarController {

    public interface PositionMapper {
        int mapIndexToPagerPosition(int tabIndex);
    }

    private static class ColgramDockShellFrame extends FrameLayout implements ItemOptions.ScrimOccluder {
        private BlurredBackgroundDrawable occluderBg;

        ColgramDockShellFrame(Context context) {
            super(context);
        }

        void setOccluderBackground(BlurredBackgroundDrawable bg) {
            this.occluderBg = bg;
        }

        @Override
        public void getScrimOcclusions(Utilities.Callback<Path> shapes) {
            if (occluderBg != null) {
                shapes.run(occluderBg.getPath());
            } else if (getBackground() instanceof BlurredBackgroundDrawable) {
                shapes.run(((BlurredBackgroundDrawable) getBackground()).getPath());
            }
        }
    }

    private final MainTabsActivity activity;
    private Context context;
    private FrameLayout contentView;
    private FrameLayout tabsViewWrapper;
    private MainTabsLayout tabsView;
    private BlurredBackgroundDrawable tabsViewBackground;
    private BlurredBackgroundDrawableViewFactory glassFactory;
    private ViewPagerActivity.ViewPagerActivityPagerLayout viewPager;
    private Theme.ResourcesProvider resourceProvider;
    private PositionMapper indexMapper;
    private Runnable onUiSyncCallback;

    private FrameLayout colgramDockShell;
    private BlurredBackgroundDrawable colgramDockBackground;
    private ColgramDockPager colgramDockPager;
    private ColgramPageDotsView colgramPageDotsView;
    private final ArrayList<ColgramExtraTabHolder> extraTabHolders = new ArrayList<>();

    private ColgramBottomBarPolicy.TabProjection currentProjection;
    private boolean lastCallTabsVisible;
    private boolean listenerRegistered;
    private boolean rebuildingUi;

    private final Runnable configListener = () -> AndroidUtilities.runOnUIThread(this::onConfigChanged);

    public ColgramBottomBarController(MainTabsActivity activity) {
        this.activity = activity;
    }

    public void attach(
            Context context,
            FrameLayout contentView,
            FrameLayout tabsViewWrapper,
            MainTabsLayout tabsView,
            BlurredBackgroundDrawable tabsViewBackground,
            BlurredBackgroundDrawableViewFactory glassFactory,
            ViewPagerActivity.ViewPagerActivityPagerLayout viewPager,
            Theme.ResourcesProvider resourceProvider,
            PositionMapper indexMapper,
            Runnable onUiSyncCallback) {
        this.context = context;
        this.contentView = contentView;
        this.tabsViewWrapper = tabsViewWrapper;
        this.tabsView = tabsView;
        this.tabsViewBackground = tabsViewBackground;
        this.glassFactory = glassFactory;
        this.viewPager = viewPager;
        this.resourceProvider = resourceProvider;
        this.indexMapper = indexMapper;
        this.onUiSyncCallback = onUiSyncCallback;
        this.lastCallTabsVisible = activity != null && activity.getUserConfig() != null && activity.getUserConfig().showCallsTab;

        registerListener();
        discoverAndProject(false, true);
        rebuildDock();
    }

    public void registerListener() {
        if (!listenerRegistered) {
            ColgramBottomBarConfig.addChangeListener(configListener);
            listenerRegistered = true;
        }
    }

    public void unregisterListener() {
        if (listenerRegistered) {
            ColgramBottomBarConfig.removeChangeListener(configListener);
            listenerRegistered = false;
        }
    }

    public void detach() {
        unregisterListener();
        cancelExtraTabAnimations();
        extraTabHolders.clear();
        colgramDockShell = null;
        colgramDockBackground = null;
        colgramDockPager = null;
        colgramPageDotsView = null;
        tabsView = null;
        tabsViewWrapper = null;
        tabsViewBackground = null;
        glassFactory = null;
        viewPager = null;
        contentView = null;
        context = null;
        onUiSyncCallback = null;
    }

    public void onResume() {
        refreshExtraTabsState();
    }

    public void applyCallTabVisibility(boolean callTabsVisible, boolean animated) {
        this.lastCallTabsVisible = callTabsVisible;
        discoverAndProject(animated, false);
        updateAdaptiveMaxWidth();
    }

    public void onDynamicTabsUpdated() {
        this.lastCallTabsVisible = activity != null && activity.getUserConfig() != null && activity.getUserConfig().showCallsTab;
        discoverAndProject(true, false);
        updateAdaptiveMaxWidth();
    }

    public int getActiveFragmentsCount(int fallbackCount) {
        if (currentProjection != null && currentProjection.activeCount > 0) {
            return currentProjection.activeCount;
        }
        return fallbackCount;
    }

    public int toOriginalPagerPosition(int activePosition) {
        if (currentProjection != null && currentProjection.activeCount > 0) {
            return currentProjection.resolveOriginalPagerPosFromActivePos(activePosition);
        }
        return activePosition;
    }

    public int toActivePosition(int originalPagerPosition) {
        if (originalPagerPosition < 0) {
            return -1;
        }
        if (currentProjection != null && currentProjection.activeCount > 0) {
            return currentProjection.resolveActivePosFromOriginalPagerPos(originalPagerPosition);
        }
        return originalPagerPosition;
    }

    public int getStartActivePosition(int originalChatsPosition) {
        int pos = toActivePosition(originalChatsPosition);
        return pos >= 0 ? pos : 0;
    }

    public float computeProfileFactor(float animatedPosition, int originalProfilePosition) {
        int activeProfile = currentProjection != null
                ? currentProjection.findActivePosByKey(ColgramBottomBarPolicy.KEY_PROFILE)
                : toActivePosition(originalProfilePosition);
        if (activeProfile < 0) {
            return 0f;
        }
        return 1f - MathUtils.clamp(Math.abs(activeProfile - animatedPosition), 0f, 1f);
    }

    public void onUserSelectTab(int activePosition, boolean animated) {
        if (animated && colgramDockPager != null && colgramDockPager.getVisibility() == View.VISIBLE
                && colgramDockPager.getCurrentPage() != 0 && !colgramDockPager.isScrollingToPage(0)) {
            colgramDockPager.setCurrentPage(0, true);
        }
    }

    public void onBlurColorsUpdated() {
        int unselected = activity.getThemedColor(Theme.key_glass_tabUnselected);
        int selected = activity.getThemedColor(Theme.key_glass_tabSelected);
        if (selected == 0) {
            selected = resolveActiveDockAccent(resourceProvider);
        }
        int selectedText = activity.getThemedColor(Theme.key_glass_tabSelectedText);
        if (selectedText == 0) {
            selectedText = selected;
        }
        int defaultText = activity.getThemedColor(Theme.key_glass_defaultText);
        if (defaultText == 0) {
            defaultText = unselected;
        }
        updateExtraTabsPalette(unselected, selected, selectedText, defaultText);
        if (colgramDockBackground != null) {
            colgramDockBackground.updateColors();
        }
        if (tabsViewBackground != null) {
            tabsViewBackground.updateColors();
        }
        if (colgramDockShell != null) {
            ColgramAeroStyler.styleMainTabsDock(colgramDockShell);
        }
    }

    public float getDockHorizontalOffsetPx() {
        if (colgramDockShell != null && colgramDockShell.getVisibility() == View.VISIBLE) {
            float innerX = (colgramDockPager != null && tabsView != null) ? tabsView.getX() : 0f;
            return colgramDockShell.getX() + dp(DialogsActivity.MAIN_TABS_MARGIN) + innerX;
        }
        return tabsView != null ? tabsView.getX() : 0f;
    }

    public void updateTabsPosition(float factor) {
        if (tabsView == null) {
            return;
        }
        final boolean interactive = factor > 0.99f;
        final boolean multiPage = !ColgramBottomBarConfig.getEnabledIds().isEmpty() && colgramDockShell != null;
        if (multiPage) {
            tabsView.setClickable(true);
            tabsView.setEnabled(true);
            tabsView.setAlpha(1f);
            tabsView.setVisibility(View.VISIBLE);
            colgramDockShell.setClickable(interactive);
            colgramDockShell.setEnabled(interactive);
            colgramDockShell.setAlpha(factor);
            colgramDockShell.setVisibility(factor > 0f ? View.VISIBLE : View.GONE);
        } else {
            if (colgramDockShell != null) {
                colgramDockShell.setVisibility(View.GONE);
            }
            tabsView.setClickable(interactive);
            tabsView.setEnabled(interactive);
            tabsView.setAlpha(factor);
            tabsView.setVisibility(factor > 0f ? View.VISIBLE : View.GONE);
        }
    }

    public void refreshExtraTabsState() {
        if (extraTabHolders.isEmpty()) {
            return;
        }
        int unselected = activity.getThemedColor(Theme.key_glass_tabUnselected);
        int selected = activity.getThemedColor(Theme.key_glass_tabSelected);
        if (selected == 0) {
            selected = resolveActiveDockAccent(resourceProvider);
        }
        int selectedText = activity.getThemedColor(Theme.key_glass_tabSelectedText);
        if (selectedText == 0) {
            selectedText = selected;
        }
        int defaultText = activity.getThemedColor(Theme.key_glass_defaultText);
        if (defaultText == 0) {
            defaultText = unselected;
        }
        updateExtraTabsPalette(unselected, selected, selectedText, defaultText);
    }

    private static int resolveActiveDockAccent(Theme.ResourcesProvider rp) {
        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
        if (customAccent != 0) {
            return 0xFF000000 | customAccent;
        }
        boolean dark = rp != null ? rp.isDark() : Theme.isCurrentThemeDark();
        if (dark && org.colgram.core.ColgramConfig.isCyberThemeEnabled()) {
            return 0xFFFF3344;
        }
        int acc = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        if (acc != 0) {
            return acc;
        }
        acc = Theme.getColor(Theme.key_chats_actionBackground, rp);
        if (acc != 0) {
            return acc;
        }
        acc = Theme.getColor(Theme.key_telegram_color, rp);
        return acc != 0 ? acc : (dark ? 0xFFF8FAFC : 0xFF111820);
    }

    private void onConfigChanged() {
        if (rebuildingUi || tabsView == null || tabsViewWrapper == null) {
            return;
        }
        rebuildingUi = true;
        try {
            if (activity != null && activity.getUserConfig() != null) {
                this.lastCallTabsVisible = activity.getUserConfig().showCallsTab;
            }
            discoverAndProject(true, false);
            rebuildDock();
            refreshExtraTabsState();
            if (onUiSyncCallback != null) {
                onUiSyncCallback.run();
            }
        } finally {
            rebuildingUi = false;
        }
    }

    private void discoverAndProject(boolean animated, boolean initialAttach) {
        if (tabsView == null) {
            return;
        }
        final int totalChildren = tabsView.getChildCount();
        final ArrayList<GlassTabView> tabChildren = new ArrayList<>(totalChildren);
        for (int i = 0; i < totalChildren; i++) {
            View child = tabsView.getChildAt(i);
            if (child instanceof GlassTabView) {
                tabChildren.add((GlassTabView) child);
            }
        }
        final int childCount = tabChildren.size();
        if (childCount <= 0) {
            return;
        }

        final int[] rawOrigPos = new int[childCount];
        final String[] rawLabels = new String[childCount];
        final boolean[] rawAvatars = new boolean[childCount];
        final boolean[] initiallyVisible = new boolean[childCount];
        int maxOrigPos = -1;
        for (int i = 0; i < childCount; i++) {
            GlassTabView child = tabChildren.get(i);
            // colgram-cg83-bottombar-tag-type-fix
            Object idxTag = child.getTag();
            if (!(idxTag instanceof Integer)) {
                Object altTag = child.getTag(0x7F0A9C01);
                if (altTag instanceof Integer) {
                    idxTag = altTag;
                }
            }
            int mappedTabIndex = (idxTag instanceof Integer) ? ((Integer) idxTag) : i;
            int origPos = indexMapper != null ? indexMapper.mapIndexToPagerPosition(mappedTabIndex) : mappedTabIndex;
            if (origPos < 0) {
                origPos = mappedTabIndex;
            }
            rawOrigPos[i] = origPos;
            if (origPos > maxOrigPos) {
                maxOrigPos = origPos;
            }
            rawLabels[i] = extractTabLabel(child);
            rawAvatars[i] = hasAvatarView(child);
            initiallyVisible[i] = child.getVisibility() == View.VISIBLE;
        }

        final ArrayList<ColgramBottomBarPolicy.DiscoveredTabRecord> discovered = new ArrayList<>(childCount);
        final ArrayList<ColgramBottomBarPolicy.LiveTabSlot> rawSlots = new ArrayList<>(childCount);
        final int[] childToActiveSlotIndex = new int[childCount];
        Arrays.fill(childToActiveSlotIndex, -1);

        for (int i = 0; i < childCount; i++) {
            GlassTabView child = tabChildren.get(i);
            Object idxTag = child.getTag();
            if (!(idxTag instanceof Integer)) {
                Object altTag = child.getTag(0x7F0A9C01);
                if (altTag instanceof Integer) {
                    idxTag = altTag;
                }
            }
            int mappedTabIndex = (idxTag instanceof Integer) ? ((Integer) idxTag) : i;
            Object keyTag = child.getTag(0x7F0A9C01);
            String key;
            if (keyTag instanceof String && !((String) keyTag).trim().isEmpty()) {
                key = ((String) keyTag).trim();
            } else {
                key = ColgramBottomBarPolicy.classifyNativeTab(
                        rawLabels[i],
                        mappedTabIndex,
                        rawOrigPos[i],
                        childCount,
                        maxOrigPos,
                        rawAvatars[i],
                        lastCallTabsVisible);
            }
            discovered.add(new ColgramBottomBarPolicy.DiscoveredTabRecord(
                    key,
                    rawLabels[i],
                    rawOrigPos[i],
                    ColgramBottomBarPolicy.isToggleLocked(key)));
            rawSlots.add(new ColgramBottomBarPolicy.LiveTabSlot(key, rawLabels[i], i, rawOrigPos[i]));
        }

        final Set<String> disabledKeys = ColgramBottomBarConfig.getDisabledNativeKeys();
        final List<ColgramBottomBarPolicy.LiveTabSlot> activeSlots =
                ColgramBottomBarPolicy.resolveActiveSlotsForDuplicatePositions(
                        rawSlots, initiallyVisible, lastCallTabsVisible, disabledKeys);
        for (int s = 0; s < activeSlots.size(); s++) {
            int childIdx = activeSlots.get(s).tabIndex;
            if (childIdx >= 0 && childIdx < childCount) {
                childToActiveSlotIndex[childIdx] = s;
            }
        }

        ColgramBottomBarConfig.recordDiscoveredNativeTabs(discovered);

        final ColgramBottomBarPolicy.TabProjection prevProjection = currentProjection;
        final ColgramBottomBarPolicy.TabProjection nextProjection =
                ColgramBottomBarPolicy.computeProjection(activeSlots, disabledKeys);

        for (int i = 0; i < childCount; i++) {
            GlassTabView child = tabChildren.get(i);
            int slotIdx = childToActiveSlotIndex[i];
            boolean show = slotIdx >= 0 && slotIdx < nextProjection.visibleByTabIndex.length
                    && nextProjection.visibleByTabIndex[slotIdx];
            tabsView.setViewVisible(child, show, animated);
        }

        boolean initialMismatch = false;
        if (prevProjection == null && initialAttach) {
            if (nextProjection.activeCount != (maxOrigPos + 1)) {
                initialMismatch = true;
            } else {
                for (int p = 0; p < nextProjection.activeToOriginalPagerPos.length; p++) {
                    if (nextProjection.activeToOriginalPagerPos[p] != p) {
                        initialMismatch = true;
                        break;
                    }
                }
            }
        }
        final boolean mappingChanged = prevProjection == null
                ? initialMismatch
                : !Arrays.equals(prevProjection.activeToOriginalPagerPos, nextProjection.activeToOriginalPagerPos);

        if (mappingChanged && viewPager != null && viewPager.adapter != null) {
            final int prevActivePos = viewPager.getCurrentPosition();
            final int prevOrigPos = prevProjection != null
                    ? prevProjection.resolveOriginalPagerPosFromActivePos(prevActivePos)
                    : prevActivePos;
            int targetActivePos = nextProjection.resolveActivePosFromOriginalPagerPos(prevOrigPos);
            if (targetActivePos < 0) {
                targetActivePos = nextProjection.clampActivePos(0);
            }

            if (prevProjection != null) {
                reconcileFragments(prevProjection, nextProjection);
            } else {
                reconcileInitialFragments(nextProjection);
            }
            currentProjection = nextProjection;
            viewPager.setPosition(targetActivePos);
            viewPager.rebuild(false);
            activity.selectTab(targetActivePos, false);
        } else {
            currentProjection = nextProjection;
        }
    }

    private void reconcileInitialFragments(ColgramBottomBarPolicy.TabProjection nextProjection) {
        SparseArray<ViewPagerActivity.FragmentState> arr = activity.fragmentsArr;
        if (arr == null || arr.size() == 0) {
            return;
        }
        SparseArray<ViewPagerActivity.FragmentState> kept = new SparseArray<>();
        ArrayList<Integer> toDrop = new ArrayList<>();
        for (int i = 0; i < arr.size(); i++) {
            int origPos = arr.keyAt(i);
            int nextPos = nextProjection.resolveActivePosFromOriginalPagerPos(origPos);
            if (nextPos < 0) {
                toDrop.add(origPos);
            } else {
                kept.put(nextPos, arr.valueAt(i));
            }
        }
        for (int i = 0; i < toDrop.size(); i++) {
            activity.dropFragmentAtPosition(toDrop.get(i));
        }
        arr.clear();
        for (int i = 0; i < kept.size(); i++) {
            arr.put(kept.keyAt(i), kept.valueAt(i));
        }
    }

    private void reconcileFragments(
            ColgramBottomBarPolicy.TabProjection prevProjection,
            ColgramBottomBarPolicy.TabProjection nextProjection) {
        SparseArray<ViewPagerActivity.FragmentState> arr = activity.fragmentsArr;
        if (arr == null || arr.size() == 0) {
            return;
        }
        ArrayList<Integer> oldPosToDrop = new ArrayList<>();
        SparseArray<ViewPagerActivity.FragmentState> keptByNextPos = new SparseArray<>();

        for (int i = 0; i < arr.size(); i++) {
            int oldActivePos = arr.keyAt(i);
            ViewPagerActivity.FragmentState state = arr.valueAt(i);
            if (state == null) {
                continue;
            }
            int origPos = prevProjection.resolveOriginalPagerPosFromActivePos(oldActivePos);
            int nextActivePos = nextProjection.resolveActivePosFromOriginalPagerPos(origPos);
            if (nextActivePos < 0) {
                oldPosToDrop.add(oldActivePos);
            } else {
                keptByNextPos.put(nextActivePos, state);
            }
        }

        for (int i = 0; i < oldPosToDrop.size(); i++) {
            int oldPos = oldPosToDrop.get(i);
            ViewPagerActivity.FragmentState st = arr.get(oldPos);
            if (st != null && st.fragment != null) {
                if (st.fragment.getFragmentView() != null) {
                    AndroidUtilities.removeFromParent(st.fragment.getFragmentView());
                }
                if (st.fragment.getActionBar() != null) {
                    AndroidUtilities.removeFromParent(st.fragment.getActionBar());
                }
            }
            activity.dropFragmentAtPosition(oldPos);
        }

        arr.clear();
        for (int i = 0; i < keptByNextPos.size(); i++) {
            arr.put(keptByNextPos.keyAt(i), keptByNextPos.valueAt(i));
        }
    }

    private static String extractTabLabel(View view) {
        if (!(view instanceof ViewGroup)) {
            if (view != null && view.getContentDescription() != null) {
                return view.getContentDescription().toString();
            }
            return "";
        }
        ViewGroup vg = (ViewGroup) view;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View c = vg.getChildAt(i);
            if (c instanceof TextView) {
                CharSequence cs = ((TextView) c).getText();
                if (cs != null && cs.length() > 0) {
                    return cs.toString();
                }
            }
        }
        if (view.getContentDescription() != null) {
            return view.getContentDescription().toString();
        }
        return "";
    }

    private static boolean hasAvatarView(View view) {
        if (!(view instanceof ViewGroup)) {
            return false;
        }
        ViewGroup vg = (ViewGroup) view;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View c = vg.getChildAt(i);
            if (c instanceof BackupImageView) {
                return true;
            }
        }
        return false;
    }

    public void rebuildDock() {
        if (context == null || tabsView == null || tabsViewWrapper == null) {
            return;
        }
        List<String> extraIds = ColgramBottomBarConfig.getEnabledIds();
        if (extraIds.isEmpty()) {
            cancelExtraTabAnimations();
            extraTabHolders.clear();
            if (colgramDockShell != null) {
                colgramDockShell.setVisibility(View.GONE);
            }
            AndroidUtilities.removeFromParent(tabsView);
            int basePad = dp(DialogsActivity.MAIN_TABS_MARGIN + 4);
            tabsView.setPadding(basePad, basePad, basePad, basePad);
            updateAdaptiveMaxWidth();
            tabsView.setBackground(tabsViewBackground);
            if (tabsViewBackground != null) {
                tabsViewBackground.updateColors();
            }
            tabsViewWrapper.addView(tabsView, 0, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
            tabsView.invalidate();
            if (onUiSyncCallback != null) {
                onUiSyncCallback.run();
            }
            return;
        }

        if (colgramDockShell == null) {
            final ColgramDockShellFrame dockShell = new ColgramDockShellFrame(context) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int availW = MeasureSpec.getSize(widthMeasureSpec);
                    int adaptiveNative = computeAdaptiveDockWidthPx(availW) + dp(DialogsActivity.MAIN_TABS_MARGIN * 2);
                    int baseMinDock = dp(328 + DialogsActivity.MAIN_TABS_MARGIN * 2);
                    int targetMax = Math.min(availW, Math.max(adaptiveNative, baseMinDock));
                    int w = targetMax > 0 ? targetMax : availW;
                    super.onMeasure(
                            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS), MeasureSpec.EXACTLY));
                }
            };
            colgramDockShell = dockShell;
            if (glassFactory != null) {
                colgramDockBackground = glassFactory.create(
                        colgramDockShell, BlurredBackgroundProviderImpl.mainTabs(resourceProvider));
                colgramDockBackground.setRadius(dp(DialogsActivity.MAIN_TABS_HEIGHT / 2f));
                colgramDockBackground.setPadding(dp(DialogsActivity.MAIN_TABS_MARGIN - 0.334f));
                dockShell.setOccluderBackground(colgramDockBackground);
                colgramDockShell.setBackground(colgramDockBackground);
            }
            ColgramAeroStyler.styleMainTabsDock(colgramDockShell);

            colgramDockPager = new ColgramDockPager(context);
            colgramDockPager.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(DialogsActivity.MAIN_TABS_HEIGHT / 2f));
                }
            });
            colgramDockPager.setClipToOutline(true);
            colgramDockShell.addView(colgramDockPager, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, DialogsActivity.MAIN_TABS_HEIGHT, Gravity.CENTER,
                    DialogsActivity.MAIN_TABS_MARGIN, DialogsActivity.MAIN_TABS_MARGIN,
                    DialogsActivity.MAIN_TABS_MARGIN, DialogsActivity.MAIN_TABS_MARGIN));

            colgramPageDotsView = new ColgramPageDotsView(context);
            colgramDockShell.addView(colgramPageDotsView, LayoutHelper.createFrame(
                    LayoutHelper.WRAP_CONTENT, 5, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL,
                    0, 0, 0, 2));

            colgramDockPager.setOnScrollProgressListener(progress -> {
                if (colgramPageDotsView != null) {
                    colgramPageDotsView.setScrollProgress(progress);
                }
            });

            tabsViewWrapper.addView(colgramDockShell, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        }

        colgramDockPager.removeAllViews();
        cancelExtraTabAnimations();
        extraTabHolders.clear();

        AndroidUtilities.removeFromParent(tabsView);
        tabsView.setBackground(null);
        tabsView.setPadding(dp(4), 0, dp(4), 0);
        updateAdaptiveMaxWidth();
        tabsView.setVisibility(View.VISIBLE);
        tabsView.setAlpha(1f);
        colgramDockPager.addView(tabsView, new ViewGroup.LayoutParams(
                LayoutHelper.WRAP_CONTENT, dp(DialogsActivity.MAIN_TABS_HEIGHT)));

        final int slotsPerPage = computeExtraSlotsPerPage();
        final int extraPages = (extraIds.size() + slotsPerPage - 1) / slotsPerPage;
        for (int page = 0; page < extraPages; page++) {
            final int start = page * slotsPerPage;
            final int end = Math.min(extraIds.size(), start + slotsPerPage);
            LinearLayout row = new LinearLayout(context) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int totalW = Math.max(1, MeasureSpec.getSize(widthMeasureSpec) - getPaddingLeft() - getPaddingRight());
                    int slotW = Math.max(dp(48), totalW / Math.max(1, slotsPerPage));
                    for (int c = 0; c < getChildCount(); c++) {
                        ViewGroup.LayoutParams clp = getChildAt(c).getLayoutParams();
                        if (clp != null) {
                            clp.width = slotW;
                        }
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                }
            };
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            row.setPadding(dp(4), 0, dp(4), 0);

            for (int idx = start; idx < end; idx++) {
                ColgramBottomBarConfig.ButtonDef def = ColgramBottomBarConfig.findDef(extraIds.get(idx));
                if (def == null) {
                    continue;
                }
                ColgramExtraTabHolder holder = createExtraTabButton(context, def);
                extraTabHolders.add(holder);
                row.addView(holder.root, LayoutHelper.createLinear(76, LayoutHelper.MATCH_PARENT, Gravity.CENTER_VERTICAL));
            }
            colgramDockPager.addView(row, new ViewGroup.LayoutParams(
                    LayoutHelper.MATCH_PARENT, dp(DialogsActivity.MAIN_TABS_HEIGHT)));
        }

        colgramDockShell.setVisibility(View.VISIBLE);
        if (colgramPageDotsView != null) {
            colgramPageDotsView.setPageCount(1 + extraPages);
            colgramPageDotsView.setScrollProgress(0f);
        }
        colgramDockPager.setCurrentPage(0, false);
        refreshExtraTabsState();
        if (onUiSyncCallback != null) {
            onUiSyncCallback.run();
        }
    }

    private void updateAdaptiveMaxWidth() {
        if (tabsView == null) {
            return;
        }
        int screenW = contentView != null && contentView.getMeasuredWidth() > 0
                ? contentView.getMeasuredWidth()
                : AndroidUtilities.displaySize.x;
        tabsView.setMaxWidth(computeAdaptiveDockWidthPx(screenW));
    }

    private int computeAdaptiveDockWidthPx(int availableScreenW) {
        int visibleCount = currentProjection != null && currentProjection.activeCount > 0
                ? currentProjection.activeCount
                : Math.max(1, tabsView != null ? tabsView.getChildCount() : 4);
        int paddingSum = tabsView != null
                ? (tabsView.getPaddingLeft() + tabsView.getPaddingRight())
                : dp(DialogsActivity.MAIN_TABS_MARGIN * 2 + 8);
        int margins = dp(DialogsActivity.MAIN_TABS_MARGIN * 2);
        return ColgramBottomBarPolicy.computeAdaptiveDockWidthPx(
                availableScreenW, margins, paddingSum, visibleCount, AndroidUtilities.density);
    }

    private int computeExtraSlotsPerPage() {
        int screenW = contentView != null && contentView.getMeasuredWidth() > 0
                ? contentView.getMeasuredWidth()
                : AndroidUtilities.displaySize.x;
        int dockInnerW = Math.min(screenW - dp(DialogsActivity.MAIN_TABS_MARGIN * 4), dp(328));
        return ColgramBottomBarPolicy.computeExtraSlotsPerPage(dockInnerW, dp(72), 4);
    }

    private ColgramExtraTabHolder createExtraTabButton(Context ctx, ColgramBottomBarConfig.ButtonDef def) {
        FrameLayout root = new FrameLayout(ctx);
        root.setClickable(true);
        root.setFocusable(true);
        root.setContentDescription(def.fullName);

        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setCornerRadius(dp(24));
        root.setBackground(pillBg);

        ImageView icon = new ImageView(ctx);
        if (def.iconRes == R.drawable.koliti_avatar) {
            ColgramAeroStyler.applyKolitiAvatar(icon);
            icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        } else {
            icon.setImageResource(def.iconRes);
            icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        }
        root.addView(icon, LayoutHelper.createFrame(21, 21, Gravity.CENTER_HORIZONTAL | Gravity.TOP, 0, 5, 0, 0));

        TextView label = new TextView(ctx);
        label.setText(def.label);
        label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
        label.setTypeface(AndroidUtilities.bold());
        label.setSingleLine(true);
        label.setMaxLines(1);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setGravity(Gravity.CENTER);
        label.setPadding(dp(2), 0, dp(2), 0);
        root.addView(label, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL | Gravity.TOP, 0, 28f, 0, 0));

        ColgramMenuChrome.attachSpringPress(root);
        ColgramExtraTabHolder holder = new ColgramExtraTabHolder(def, root, pillBg, icon, label);
        root.setOnClickListener(v -> ColgramBottomBarConfig.executeAction(
                activity, def.id, this::refreshExtraTabsState));
        return holder;
    }

    private void cancelExtraTabAnimations() {
        for (int i = 0; i < extraTabHolders.size(); i++) {
            ColgramExtraTabHolder h = extraTabHolders.get(i);
            if (h != null && h.stateAnim != null) {
                h.stateAnim.cancel();
                h.stateAnim = null;
            }
        }
    }

    private void updateExtraTabsPalette(int unselected, int selected, int selectedText, int defaultText) {
        final boolean richMotion = ColgramMenuChrome.canRunRichMotion(context);
        final int activeText = selectedText != 0 ? selectedText : selected;
        for (int i = 0; i < extraTabHolders.size(); i++) {
            final ColgramExtraTabHolder h = extraTabHolders.get(i);
            final boolean active = ColgramBottomBarConfig.isActionActive(h.def.id);
            final int targetPill = active ? Theme.multAlpha(selected, 0.14f) : 0x00000000;
            final int targetIcon = active ? selected : unselected;
            final int targetText = active ? activeText : defaultText;
            final boolean tintIcon = h.def.iconRes != R.drawable.koliti_avatar;

            if (h.stateAnim != null) {
                h.stateAnim.cancel();
                h.stateAnim = null;
            }

            if (richMotion && h.hasBoundState && h.lastActive != active) {
                final int fromPill = h.lastPillColor;
                final int fromIcon = h.lastIconColor;
                final int fromText = h.lastTextColor;
                ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
                anim.setDuration(220L);
                anim.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
                anim.addUpdateListener(a -> {
                    float t = (float) a.getAnimatedValue();
                    int cPill = ColorUtils.blendARGB(fromPill, targetPill, t);
                    int cIcon = ColorUtils.blendARGB(fromIcon, targetIcon, t);
                    int cText = ColorUtils.blendARGB(fromText, targetText, t);
                    h.pillBg.setColor(cPill);
                    if (tintIcon) {
                        h.icon.setColorFilter(cIcon, PorterDuff.Mode.SRC_IN);
                    }
                    h.label.setTextColor(cText);
                    h.lastPillColor = cPill;
                    h.lastIconColor = cIcon;
                    h.lastTextColor = cText;
                });
                h.stateAnim = anim;
                h.lastActive = active;
                anim.start();
            } else {
                h.pillBg.setColor(targetPill);
                if (tintIcon) {
                    h.icon.setColorFilter(targetIcon, PorterDuff.Mode.SRC_IN);
                }
                h.label.setTextColor(targetText);
                h.lastPillColor = targetPill;
                h.lastIconColor = targetIcon;
                h.lastTextColor = targetText;
                h.lastActive = active;
                h.hasBoundState = true;
            }
        }
        if (colgramPageDotsView != null) {
            colgramPageDotsView.updateThemeColors(selected, unselected);
        }
    }

    private static int dp(float v) {
        return AndroidUtilities.dp(v);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static final class ColgramExtraTabHolder {
        final ColgramBottomBarConfig.ButtonDef def;
        final FrameLayout root;
        final GradientDrawable pillBg;
        final ImageView icon;
        final TextView label;
        boolean hasBoundState;
        boolean lastActive;
        int lastPillColor;
        int lastIconColor;
        int lastTextColor;
        ValueAnimator stateAnim;

        ColgramExtraTabHolder(ColgramBottomBarConfig.ButtonDef def, FrameLayout root,
                GradientDrawable pillBg, ImageView icon, TextView label) {
            this.def = def;
            this.root = root;
            this.pillBg = pillBg;
            this.icon = icon;
            this.label = label;
        }
    }

    private static final class ColgramDockPager extends ViewGroup {
        interface ProgressListener {
            void onProgress(float pageProgress);
        }

        private final OverScroller scroller;
        private final int touchSlop;
        private final int minFlingVel;
        private final int maxFlingVel;
        private VelocityTracker velocityTracker;
        private ProgressListener progressListener;
        private int pageWidth;
        private int lastMeasuredPageWidth;
        private int currentPage;
        private int targetAnimatingPage = -1;
        private float downX;
        private float downY;
        private float lastX;
        private int activePointerId = MotionEvent.INVALID_POINTER_ID;
        private boolean dragging;

        ColgramDockPager(Context context) {
            super(context);
            scroller = new OverScroller(context, CubicBezierInterpolator.EASE_OUT_QUINT);
            ViewConfiguration vc = ViewConfiguration.get(context);
            touchSlop = vc.getScaledTouchSlop();
            minFlingVel = vc.getScaledMinimumFlingVelocity();
            maxFlingVel = vc.getScaledMaximumFlingVelocity();
        }

        void setOnScrollProgressListener(ProgressListener listener) {
            this.progressListener = listener;
        }

        int getCurrentPage() {
            return currentPage;
        }

        boolean isScrollingToPage(int page) {
            return !scroller.isFinished() && targetAnimatingPage == page;
        }

        void setCurrentPage(int page, boolean animated) {
            int maxPage = Math.max(0, getChildCount() - 1);
            int clamped = MathUtils.clamp(page, 0, maxPage);
            if (animated && clamped == currentPage && (!scroller.isFinished() ? targetAnimatingPage == clamped : Math.abs(getScrollX() - clamped * pageWidth) <= 1)) {
                return;
            }
            currentPage = clamped;
            if (pageWidth <= 0) {
                targetAnimatingPage = -1;
                if (progressListener != null) {
                    progressListener.onProgress(currentPage);
                }
                return;
            }
            int targetX = currentPage * pageWidth;
            if (!scroller.isFinished()) {
                scroller.abortAnimation();
            }
            if (animated) {
                targetAnimatingPage = currentPage;
                scroller.startScroll(getScrollX(), 0, targetX - getScrollX(), 0, 260);
                postInvalidateOnAnimation();
            } else {
                targetAnimatingPage = -1;
                scrollTo(targetX, 0);
                applyPageDepthTransform();
                if (progressListener != null) {
                    progressListener.onProgress(currentPage);
                }
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            pageWidth = Math.max(1, MeasureSpec.getSize(widthMeasureSpec));
            int h = dp(DialogsActivity.MAIN_TABS_HEIGHT);
            int childWExact = MeasureSpec.makeMeasureSpec(pageWidth, MeasureSpec.EXACTLY);
            int childWAtMost = MeasureSpec.makeMeasureSpec(pageWidth, MeasureSpec.AT_MOST);
            int childHSpec = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                int wSpec = (child instanceof MainTabsLayout) ? childWAtMost : childWExact;
                child.measure(wSpec, childHSpec);
            }
            setMeasuredDimension(pageWidth, h);
            if (!dragging && scroller.isFinished() && (pageWidth != lastMeasuredPageWidth || getScrollX() != currentPage * pageWidth)) {
                int maxPage = Math.max(0, getChildCount() - 1);
                currentPage = MathUtils.clamp(currentPage, 0, maxPage);
                scrollTo(currentPage * pageWidth, 0);
            }
            lastMeasuredPageWidth = pageWidth;
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int h = b - t;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                int cw = Math.min(pageWidth, child.getMeasuredWidth());
                if (cw <= 0 || !(child instanceof MainTabsLayout)) {
                    cw = pageWidth;
                }
                int left = i * pageWidth + Math.max(0, (pageWidth - cw) / 2);
                child.layout(left, 0, left + cw, h);
            }
            applyPageDepthTransform();
        }

        @Override
        protected void onScrollChanged(int l, int t, int oldl, int oldt) {
            super.onScrollChanged(l, t, oldl, oldt);
            applyPageDepthTransform();
        }

        private void applyPageDepthTransform() {
            final int count = getChildCount();
            if (count <= 1 || pageWidth <= 0) {
                for (int i = 0; i < count; i++) {
                    View c = getChildAt(i);
                    if (c != null) {
                        c.setScaleX(1f);
                        c.setScaleY(1f);
                        c.setAlpha(1f);
                    }
                }
                return;
            }
            final boolean rich = ColgramMenuChrome.canRunRichMotion(getContext());
            final float scrollPage = (float) getScrollX() / (float) pageWidth;
            for (int i = 0; i < count; i++) {
                View c = getChildAt(i);
                if (c == null) continue;
                if (!rich) {
                    c.setScaleX(1f);
                    c.setScaleY(1f);
                    c.setAlpha(1f);
                } else {
                    float dist = Math.min(1f, Math.abs(scrollPage - i));
                    float scale = 1f - 0.04f * dist;
                    float alpha = 1f - 0.35f * dist;
                    c.setScaleX(scale);
                    c.setScaleY(scale);
                    c.setAlpha(alpha);
                }
            }
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (getChildCount() <= 1) {
                return false;
            }
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (!scroller.isFinished()) {
                    scroller.abortAnimation();
                    targetAnimatingPage = -1;
                }
                activePointerId = ev.getPointerId(0);
                downX = lastX = ev.getX(0);
                downY = ev.getY(0);
                dragging = false;
                if (velocityTracker == null) {
                    velocityTracker = VelocityTracker.obtain();
                } else {
                    velocityTracker.clear();
                }
                velocityTracker.addMovement(ev);
                return false;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                int pointerIdx = ev.findPointerIndex(activePointerId);
                if (pointerIdx < 0) {
                    return false;
                }
                if (velocityTracker != null) {
                    velocityTracker.addMovement(ev);
                }
                float curX = ev.getX(pointerIdx);
                float curY = ev.getY(pointerIdx);
                float dx = Math.abs(curX - downX);
                float dy = Math.abs(curY - downY);
                if (dx > touchSlop && dx > dy * 1.1f) {
                    dragging = true;
                    lastX = curX;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return true;
                }
            } else if (action == MotionEvent.ACTION_POINTER_UP) {
                onSecondaryPointerUp(ev);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                dragging = false;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                if (velocityTracker != null) {
                    velocityTracker.recycle();
                    velocityTracker = null;
                }
            }
            return dragging;
        }

        private void onSecondaryPointerUp(MotionEvent ev) {
            int pointerIndex = ev.getActionIndex();
            int pointerId = ev.getPointerId(pointerIndex);
            if (pointerId == activePointerId) {
                int newPointerIndex = pointerIndex == 0 ? 1 : 0;
                if (newPointerIndex < ev.getPointerCount()) {
                    activePointerId = ev.getPointerId(newPointerIndex);
                    lastX = ev.getX(newPointerIndex);
                    downX = lastX;
                    downY = ev.getY(newPointerIndex);
                } else {
                    activePointerId = MotionEvent.INVALID_POINTER_ID;
                }
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (getChildCount() <= 1) {
                return false;
            }
            if (velocityTracker == null) {
                velocityTracker = VelocityTracker.obtain();
            }
            velocityTracker.addMovement(ev);
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (!scroller.isFinished()) {
                    scroller.abortAnimation();
                    targetAnimatingPage = -1;
                }
                activePointerId = ev.getPointerId(0);
                downX = lastX = ev.getX(0);
                downY = ev.getY(0);
                return true;
            } else if (action == MotionEvent.ACTION_MOVE) {
                int pointerIdx = ev.findPointerIndex(activePointerId);
                if (pointerIdx < 0) {
                    return true;
                }
                float curX = ev.getX(pointerIdx);
                if (!dragging && Math.abs(curX - downX) > touchSlop) {
                    dragging = true;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                }
                if (dragging && pageWidth > 0) {
                    float delta = lastX - curX;
                    int maxScroll = Math.max(0, (getChildCount() - 1) * pageWidth);
                    int next = MathUtils.clamp(Math.round(getScrollX() + delta), 0, maxScroll);
                    scrollTo(next, 0);
                    if (progressListener != null) {
                        progressListener.onProgress((float) next / pageWidth);
                    }
                }
                lastX = curX;
                return true;
            } else if (action == MotionEvent.ACTION_POINTER_UP) {
                onSecondaryPointerUp(ev);
                return true;
            } else if (action == MotionEvent.ACTION_CANCEL) {
                if (dragging) {
                    setCurrentPage(currentPage, true);
                }
                dragging = false;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                if (velocityTracker != null) {
                    velocityTracker.recycle();
                    velocityTracker = null;
                }
                return true;
            } else if (action == MotionEvent.ACTION_UP) {
                if (dragging && pageWidth > 0) {
                    velocityTracker.computeCurrentVelocity(1000, maxFlingVel);
                    float vx = activePointerId != MotionEvent.INVALID_POINTER_ID
                            ? velocityTracker.getXVelocity(activePointerId)
                            : velocityTracker.getXVelocity();
                    int maxPage = Math.max(0, getChildCount() - 1);
                    int target;
                    if (vx < -minFlingVel) {
                        target = Math.min(maxPage, currentPage + 1);
                    } else if (vx > minFlingVel) {
                        target = Math.max(0, currentPage - 1);
                    } else {
                        target = MathUtils.clamp(Math.round((float) getScrollX() / pageWidth), 0, maxPage);
                    }
                    setCurrentPage(target, true);
                }
                dragging = false;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                if (velocityTracker != null) {
                    velocityTracker.recycle();
                    velocityTracker = null;
                }
                return true;
            }
            return super.onTouchEvent(ev);
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            dragging = false;
            activePointerId = MotionEvent.INVALID_POINTER_ID;
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
        }

        @Override
        public void computeScroll() {
            if (scroller.computeScrollOffset()) {
                int x = scroller.getCurrX();
                scrollTo(x, 0);
                applyPageDepthTransform();
                if (progressListener != null && pageWidth > 0) {
                    progressListener.onProgress((float) x / pageWidth);
                }
                postInvalidateOnAnimation();
            } else {
                targetAnimatingPage = -1;
            }
        }
    }

    private static final class ColgramPageDotsView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF pillRect = new RectF();
        private int pageCount = 1;
        private float scrollProgress = 0f;
        private int activeColor;
        private int inactiveColor = 0x55888888;

        ColgramPageDotsView(Context context) {
            super(context);
            updateThemeColors(Theme.getColor(Theme.key_glass_tabSelected), Theme.getColor(Theme.key_glass_tabUnselected));
        }

        void setPageCount(int count) {
            this.pageCount = Math.max(1, count);
            setVisibility(this.pageCount > 1 ? VISIBLE : GONE);
            requestLayout();
            invalidate();
        }

        void setScrollProgress(float progress) {
            float clamped = MathUtils.clamp(progress, 0f, Math.max(0, pageCount - 1));
            if (Math.abs(this.scrollProgress - clamped) > 0.002f) {
                this.scrollProgress = clamped;
                invalidate();
            }
        }

        void updateThemeColors(int selected, int unselected) {
            this.activeColor = selected != 0 ? selected : resolveActiveDockAccent(null);
            this.inactiveColor = Theme.multAlpha(unselected != 0 ? unselected : 0xFF94A3B8, 0.42f);
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (pageCount <= 1) {
                setMeasuredDimension(0, dp(5));
                return;
            }
            float dot = AndroidUtilities.dpf2(3.5f);
            float activeW = AndroidUtilities.dpf2(10f);
            float gap = AndroidUtilities.dpf2(4.5f);
            int w = (int) Math.ceil(activeW + (pageCount - 1) * (dot + gap) + AndroidUtilities.dpf2(4f));
            setMeasuredDimension(w, dp(5));
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            if (pageCount <= 1) return;
            float dot = AndroidUtilities.dpf2(3.5f);
            float activeW = AndroidUtilities.dpf2(10f);
            float gap = AndroidUtilities.dpf2(4.5f);
            float totalW = activeW + (pageCount - 1) * (dot + gap);
            float x = (getWidth() - totalW) * 0.5f;
            float cy = getHeight() * 0.5f;
            float r = dot * 0.5f;

            for (int i = 0; i < pageCount; i++) {
                float closeness = Math.max(0f, 1f - Math.abs(scrollProgress - i));
                float w = lerp(dot, activeW, closeness);
                paint.setColor(ColorUtils.blendARGB(inactiveColor, activeColor, closeness));
                pillRect.set(x, cy - r, x + w, cy + r);
                canvas.drawRoundRect(pillRect, r, r, paint);
                x += w + gap;
            }
        }
    }
}

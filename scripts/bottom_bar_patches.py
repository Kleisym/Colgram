"""CG20 Modular Bottom-Bar Patches: decouples dynamic dock controller and applies live layout fixes."""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence


def _read_norm(path: str) -> tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_if_changed(path: str, old_norm: str, new_norm: str, eol: str) -> bool:
    if new_norm == old_norm:
        return False
    out = new_norm.replace("\n", eol)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(out)
    return True


def _patch_eol_variants(
    filepath: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
    marker: str = "",
) -> bool:
    """Apply an EOL-preserving, 2-pass idempotent, mtime-safe replacement."""
    if not os.path.isfile(filepath):
        return False
    norm, eol = _read_norm(filepath)
    repl_norm = replacement.replace("\r\n", "\n")
    if (marker and marker in norm) or (repl_norm and repl_norm in norm):
        return False
    for anchor in anchors:
        anchor_norm = anchor.replace("\r\n", "\n")
        if anchor_norm in norm:
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(filepath, anchor, replacement, label))
            new_norm = norm.replace(anchor_norm, repl_norm, 1)
            return _write_if_changed(filepath, norm, new_norm, eol)
    if eol_patch_fn is not None and anchors:
        return bool(eol_patch_fn(filepath, anchors[0], replacement, label))
    raise RuntimeError(f"bottom_bar_patches: anchor missing for {label} in {filepath}")


def _patch_glass_tab_view(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "Components",
        "glass",
        "GlassTabView.java",
    )
    if not os.path.isfile(path):
        return

    _patch_eol_variants(
        path,
        [
            """        LINK(TabAnimationType.STATIC, R.drawable.tabs_link_24),
        COLGRAM_BUTTONS(TabAnimationType.STATIC, R.drawable.msg_customize),
        ARTICLE(R.raw.tab_article, R.raw.tab_article_reverse),""",
            """        LINK(TabAnimationType.STATIC, R.drawable.tabs_link_24),
        ARTICLE(R.raw.tab_article, R.raw.tab_article_reverse),""",
        ],
        """        LINK(TabAnimationType.STATIC, R.drawable.tabs_link_24),
        COLGRAM_BUTTONS(TabAnimationType.STATIC, R.drawable.msg_customize),
        COLGRAM_NEWS(TabAnimationType.STATIC, R.drawable.msg_channel),
        ARTICLE(R.raw.tab_article, R.raw.tab_article_reverse),""",
        "GlassTabView.TabAnimation add COLGRAM_NEWS static channel icon",
        eol_patch_fn=eol_patch_fn,
        marker="COLGRAM_NEWS(TabAnimationType.STATIC, R.drawable.msg_channel),",
    )


def _patch_main_tabs_activity(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "MainTabsActivity.java"
    )
    if not os.path.isfile(path):
        return

    norm_init, _ = _read_norm(path)
    is_tg1346 = "private int positionChats()" in norm_init or "TABS_ORDER" in norm_init

    # 0. Native "Новости" (Channel Feed) + decoupled Settings/Calls 6-slot ViewPager constants
    if is_tg1346:
        # Telegram 13.4.6+: keep dynamic positionChats(), non-static indexToPosition(), and TABS_ORDER,
        # while decoupling Settings (3) and Calls (4) into 6 static slots (0..5) owned by ColgramBottomBarController.
        _patch_eol_variants(
            path,
            [
                """    public static final int TABS_COUNT = 4;
    /**
     * The first two pages follow the news_feed app config: News, Chats when it lets this user have News; Chats, Contacts
     * when it doesn't. The app starts at Chats either way ({@link #getStartPosition}).
     */
    private int positionChats() {
        return newsTabShown ? 1 : 0;
    }
    private int positionNewsOrContacts() {
        return newsTabShown ? 0 : 1;
    }
    /** Settings, or Calls when the user asked for that tab; with News there is no Calls tab. */
    private static final int POSITION_CALLS_OR_SETTINGS = 2;
    private static final int POSITION_PROFILE = 3;

    private static final int INDEX_CHATS = 0;
    private static final int INDEX_NEWS = 1;
    private static final int INDEX_CONTACTS = 2;
    private static final int INDEX_SETTINGS = 3;
    private static final int INDEX_CALLS = 4;
    private static final int INDEX_PROFILE = 5;

    /** The tabs left to right: News before Chats, Contacts after it (only one of the two is shown). */
    private static final int[] TABS_ORDER = {INDEX_NEWS, INDEX_CHATS, INDEX_CONTACTS, INDEX_SETTINGS, INDEX_CALLS, INDEX_PROFILE};

    private int indexToPosition(int index) {
        switch (index) {
            case INDEX_CHATS: return positionChats();
            case INDEX_NEWS:
            case INDEX_CONTACTS: return positionNewsOrContacts();
            case INDEX_SETTINGS:
            case INDEX_CALLS: return POSITION_CALLS_OR_SETTINGS;
            default: return POSITION_PROFILE;
        }
    }"""
            ],
            """    public static final int TABS_COUNT = 6;
    private static final int POSITION_CHATS = 0;
    private static final int POSITION_NEWS = 1;
    private static final int POSITION_CONTACTS = 2;
    private static final int POSITION_SETTINGS = 3;
    private static final int POSITION_CALLS = 4;
    private static final int POSITION_PROFILE = 5;
    private static final int POSITION_CALLS_OR_SETTINGS = POSITION_SETTINGS;

    private int positionChats() {
        return POSITION_CHATS;
    }
    private int positionNewsOrContacts() {
        return newsTabShown ? POSITION_NEWS : POSITION_CONTACTS;
    }

    private static final int INDEX_CHATS = 0;
    private static final int INDEX_NEWS = 1;
    private static final int INDEX_CONTACTS = 2;
    private static final int INDEX_SETTINGS = 3;
    private static final int INDEX_CALLS = 4;
    private static final int INDEX_PROFILE = 5;

    /** The tabs left to right: News before Chats, Contacts after it (ColgramBottomBarController projects active slots). */
    private static final int[] TABS_ORDER = {INDEX_NEWS, INDEX_CHATS, INDEX_CONTACTS, INDEX_SETTINGS, INDEX_CALLS, INDEX_PROFILE};

    private int indexToPosition(int index) {
        switch (index) {
            case INDEX_CHATS: return positionChats();
            case INDEX_NEWS: return POSITION_NEWS;
            case INDEX_CONTACTS: return POSITION_CONTACTS;
            case INDEX_SETTINGS: return POSITION_SETTINGS;
            case INDEX_CALLS: return POSITION_CALLS;
            default: return POSITION_PROFILE;
        }
    }""",
            "MainTabsActivity decouple POSITION_SETTINGS and POSITION_CALLS into 6 slots (13.4.6 dynamic positionChats + TABS_ORDER)",
            eol_patch_fn=eol_patch_fn,
            marker="private static final int POSITION_CALLS = 4;",
        )
    elif "private static final int POSITION_CALLS = 4;" not in norm_init:
        _patch_eol_variants(
            path,
            [
                """    public static final int TABS_COUNT = 5;
    private static final int POSITION_CHATS = 0;
    private static final int POSITION_NEWS = 1;
    private static final int POSITION_CONTACTS = 2;
    private static final int POSITION_CALLS_OR_SETTINGS = 3;
    private static final int POSITION_PROFILE = 4;

    private static final int INDEX_CHATS = 0;
    private static final int INDEX_NEWS = 1;
    private static final int INDEX_CONTACTS = 2;
    private static final int INDEX_SETTINGS = 3;
    private static final int INDEX_CALLS = 4;
    private static final int INDEX_PROFILE = 5;

    private static int indexToPosition(int index) {
        return index > INDEX_SETTINGS ? index - 1 : index;
    }""",
                """    public static final int TABS_COUNT = 4;
    private static final int POSITION_CHATS = 0;
    private static final int POSITION_CONTACTS = 1;
    private static final int POSITION_CALLS_OR_SETTINGS = 2;
    private static final int POSITION_PROFILE = 3;

    private static final int INDEX_CHATS = 0;
    private static final int INDEX_CONTACTS = 1;
    private static final int INDEX_SETTINGS = 2;
    private static final int INDEX_CALLS = 3;
    private static final int INDEX_PROFILE = 4;

    private static int indexToPosition(int index) {
        return index > 2 ? index - 1 : index;
    }""",
            ],
            """    public static final int TABS_COUNT = 6;
    private static final int POSITION_CHATS = 0;
    private static final int POSITION_NEWS = 1;
    private static final int POSITION_CONTACTS = 2;
    private static final int POSITION_SETTINGS = 3;
    private static final int POSITION_CALLS = 4;
    private static final int POSITION_PROFILE = 5;

    private static final int INDEX_CHATS = 0;
    private static final int INDEX_NEWS = 1;
    private static final int INDEX_CONTACTS = 2;
    private static final int INDEX_SETTINGS = 3;
    private static final int INDEX_CALLS = 4;
    private static final int INDEX_PROFILE = 5;

    private static int indexToPosition(int index) {
        return index;
    }""",
            "MainTabsActivity decouple POSITION_SETTINGS and POSITION_CALLS into 6 slots",
            eol_patch_fn=eol_patch_fn,
            marker="private static final int POSITION_CALLS = 4;",
        )

    if "tabs = new GlassTabView[5];" in norm_init:
        _patch_eol_variants(
            path,
            [
                """        tabs = new GlassTabView[5];
        tabs[INDEX_CHATS] = GlassTabView.createMainTab(context, resourceProvider, GlassTabView.TabAnimation.CHATS, R.string.MainTabsChats);
        tabs[INDEX_CONTACTS] = GlassTabView.createMainTab(context, resourceProvider, GlassTabView.TabAnimation.CONTACTS, R.string.MainTabsContacts);
        tabs[INDEX_SETTINGS] = GlassTabView.createMainTab(context, resourceProvider, GlassTabView.TabAnimation.SETTINGS, R.string.Settings);
        tabs[INDEX_CALLS] = GlassTabView.createMainTab(context, resourceProvider, GlassTabView.TabAnimation.CALLS, R.string.MainTabsCalls);
        tabs[INDEX_PROFILE] = GlassTabView.createAvatar(context, resourceProvider, currentAccount, R.string.MainTabsProfile);"""
            ],
            """        tabs = new GlassTabView[6];
        tabs[INDEX_CHATS] = GlassTabView.createMainTab(context, resourceProvider, GlassTabView.TabAnimation.CHATS, R.string.MainTabsChats);
        tabs[INDEX_NEWS] = GlassTabView.createMainTab(context, resourceProvider, GlassTabView.TabAnimation.COLGRAM_NEWS, R.string.FilterChannels);
        tabs[INDEX_NEWS].setText("ru".equalsIgnoreCase(LocaleController.getInstance().getCurrentLocale().getLanguage()) ? "Новости" : "News");
        tabs[INDEX_CONTACTS] = GlassTabView.createMainTab(context, resourceProvider, GlassTabView.TabAnimation.CONTACTS, R.string.MainTabsContacts);
        tabs[INDEX_SETTINGS] = GlassTabView.createMainTab(context, resourceProvider, GlassTabView.TabAnimation.SETTINGS, R.string.Settings);
        tabs[INDEX_CALLS] = GlassTabView.createMainTab(context, resourceProvider, GlassTabView.TabAnimation.CALLS, R.string.MainTabsCalls);
        tabs[INDEX_PROFILE] = GlassTabView.createAvatar(context, resourceProvider, currentAccount, R.string.MainTabsProfile);""",
            "MainTabsActivity create 6 GlassTabViews including native News tab",
            eol_patch_fn=eol_patch_fn,
            marker="GlassTabView.TabAnimation.COLGRAM_NEWS",
        )

    if "final GlassTabView view = tabs[index];" in norm_init:
        _patch_eol_variants(
            path,
            [
                """        for (final int index : TABS_ORDER) {
            final GlassTabView view = tabs[index];""",
                """        for (int index = 0; index < tabs.length; index++) {
            final GlassTabView view = tabs[index];""",
            ],
            """        for (final int index : TABS_ORDER) {
            final GlassTabView view = tabs[index];
            view.setTag(Integer.valueOf(index));
            view.setTag(0x7F0A9C01, index == INDEX_CHATS ? org.colgram.core.ColgramBottomBarPolicy.KEY_CHATS
                    : index == INDEX_NEWS ? org.colgram.core.ColgramBottomBarPolicy.KEY_NEWS
                    : index == INDEX_CONTACTS ? org.colgram.core.ColgramBottomBarPolicy.KEY_CONTACTS
                    : index == INDEX_SETTINGS ? org.colgram.core.ColgramBottomBarPolicy.KEY_SETTINGS
                    : index == INDEX_CALLS ? org.colgram.core.ColgramBottomBarPolicy.KEY_CALLS
                    : org.colgram.core.ColgramBottomBarPolicy.KEY_PROFILE);""" if is_tg1346 else """        for (int index = 0; index < tabs.length; index++) {
            final GlassTabView view = tabs[index];
            view.setTag(Integer.valueOf(index));""",
            "MainTabsActivity tag each GlassTabView with its tab index and keyed ID",
            eol_patch_fn=eol_patch_fn,
            marker="view.setTag(0x7F0A9C01," if is_tg1346 else "view.setTag(Integer.valueOf(index));",
        )

    # 1. Replace 010 inline dock fields or pristine fields with ColgramBottomBarController field
    _patch_eol_variants(
        path,
        [
            """    private BlurredBackgroundDrawable tabsViewBackground;
    private BlurredBackgroundDrawableViewFactory colgramGlassFactory;
    private FrameLayout colgramDockShell;
    private BlurredBackgroundDrawable colgramDockBackground;
    private ColgramDockPager colgramDockPager;
    private ColgramPageDotsView colgramPageDotsView;
    private final java.util.List<ColgramExtraTabHolder> colgramExtraTabHolders = new ArrayList<>();
    private final Runnable colgramBottomBarListener = () -> AndroidUtilities.runOnUIThread(this::rebuildColgramBottomDock);
    private View fadeView;""",
            """    private BlurredBackgroundDrawable tabsViewBackground;
    private View fadeView;""",
        ],
        """    private BlurredBackgroundDrawable tabsViewBackground;
    private BlurredBackgroundDrawableViewFactory colgramGlassFactory;
    private final ColgramBottomBarController colgramBarController = new ColgramBottomBarController(this);
    private View fadeView;""",
        "MainTabsActivity ColgramBottomBarController field",
        eol_patch_fn=eol_patch_fn,
        marker="private final ColgramBottomBarController colgramBarController = new ColgramBottomBarController(this);",
    )

    # 2. onResume()
    _patch_eol_variants(
        path,
        [
            """        checkUnreadCount(true);
        checkOptionalTabs();
        checkReplacedFragments(false);
        refreshColgramExtraTabsState();

        showAccountChangeHint();""",
            """        checkUnreadCount(true);
        checkOptionalTabs();
        checkReplacedFragments(false);

        showAccountChangeHint();""",
            """        checkUnreadCount(true);
        refreshColgramExtraTabsState();

        showAccountChangeHint();""",
            """        checkUnreadCount(true);

        showAccountChangeHint();""",
        ],
        """        checkUnreadCount(true);
        checkOptionalTabs();
        checkReplacedFragments(false);
        colgramBarController.onResume();

        showAccountChangeHint();""" if is_tg1346 else """        checkUnreadCount(true);
        colgramBarController.onResume();

        showAccountChangeHint();""",
        "MainTabsActivity.onResume delegate colgramBarController",
        eol_patch_fn=eol_patch_fn,
        marker="colgramBarController.onResume();",
    )

    # 3. clearViews() (present in 010-patched tree)
    _patch_eol_variants(
        path,
        [
            """        super.clearViews();
        colgramDockShell = null;
        colgramDockPager = null;
        colgramPageDotsView = null;
        colgramDockBackground = null;
        colgramGlassFactory = null;
        colgramExtraTabHolders.clear();""",
            """        super.clearViews();
        tabsView = null;""",
        ],
        """        super.clearViews();
        colgramBarController.detach();
        colgramGlassFactory = null;""",
        "MainTabsActivity.clearViews detach colgramBarController",
        eol_patch_fn=eol_patch_fn,
        marker="colgramBarController.detach();",
    )
    norm_now, _ = _read_norm(path)
    if "tabsView = null;" not in norm_now and "colgramBarController.detach();" in norm_now:
        pass
    if "colgramGlassFactory = null;\n        tabsViewWrapper = null;" in norm_now:
        _patch_eol_variants(
            path,
            [
                """        colgramGlassFactory = null;
        tabsViewWrapper = null;"""
            ],
            """        colgramGlassFactory = null;
        tabsView = null;
        tabsViewWrapper = null;""",
            "MainTabsActivity.clearViews restore tabsView null",
            eol_patch_fn=eol_patch_fn,
        )

    # 4. Tab click listener -> project original position to active pager position (guard >= 0)
    _patch_eol_variants(
        path,
        [
            """            tabs[index].setOnClickListener(v -> {
                if (viewPager == null || viewPager.isManualScrolling() || viewPager.isTouch()) {
                    return;
                }

                final int position = indexToPosition(index); // News moves Chats: the position is the one now

                if (viewPager.getCurrentPosition() == position) {
                    final BaseFragment fragment = getCurrentVisibleFragment();
                    if (fragment instanceof MainTabsActivity.TabFragmentDelegate) {
                        ((MainTabsActivity.TabFragmentDelegate) fragment).onParentScrollToTop();
                    }
                    return;
                }

                selectTab(position, true);
                viewPager.scrollToPosition(position);
            });""",
            """            final int position = indexToPosition(index);
            tabs[index].setOnClickListener(v -> {
                if (viewPager == null || viewPager.isManualScrolling() || viewPager.isTouch()) {
                    return;
                }

                if (viewPager.getCurrentPosition() == position) {
                    final BaseFragment fragment = getCurrentVisibleFragment();
                    if (fragment instanceof MainTabsActivity.TabFragmentDelegate) {
                        ((MainTabsActivity.TabFragmentDelegate) fragment).onParentScrollToTop();
                    }
                    return;
                }

                selectTab(position, true);
                viewPager.scrollToPosition(position);
            });""",
        ],
        """            tabs[index].setOnClickListener(v -> {
                final int position = indexToPosition(index);
                final int activePos = colgramBarController.toActivePosition(position);
                if (activePos < 0 || viewPager == null || viewPager.isManualScrolling() || viewPager.isTouch()) {
                    return;
                }

                if (viewPager.getCurrentPosition() == activePos) {
                    final BaseFragment fragment = getCurrentVisibleFragment();
                    if (fragment instanceof MainTabsActivity.TabFragmentDelegate) {
                        ((MainTabsActivity.TabFragmentDelegate) fragment).onParentScrollToTop();
                    }
                    return;
                }

                colgramBarController.onUserSelectTab(activePos, true);
                selectTab(activePos, true);
                viewPager.scrollToPosition(activePos);
            });""",
        "MainTabsActivity tab click uses projected activePos",
        eol_patch_fn=eol_patch_fn,
        marker="final int activePos = colgramBarController.toActivePosition(position);",
    )

    # 5. createView() blur factory + attach controller (handles both 010 and pristine, plus 13.4.6 instance lambda)
    _idx_mapper_ref = "this::indexToPosition" if is_tg1346 else "MainTabsActivity::indexToPosition"
    _patch_eol_variants(
        path,
        [
            """        iBlur3FactoryGlass.setLiquidGlassEffectAllowed(true);
        colgramGlassFactory = iBlur3FactoryGlass;""",
            """        iBlur3FactoryGlass.setLiquidGlassEffectAllowed(true);""",
            """        iBlur3FactoryGlass.setLiquidGlassEffectAllowed(LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));
        colgramGlassFactory = iBlur3FactoryGlass;""",
            """        iBlur3FactoryGlass.setLiquidGlassEffectAllowed(LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));""",
        ],
        """        iBlur3FactoryGlass.setLiquidGlassEffectAllowed(true);
        colgramGlassFactory = iBlur3FactoryGlass;""" if is_tg1346 else """        iBlur3FactoryGlass.setLiquidGlassEffectAllowed(LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));
        colgramGlassFactory = iBlur3FactoryGlass;""",
        "MainTabsActivity.createView save colgramGlassFactory",
        eol_patch_fn=eol_patch_fn,
        marker="colgramGlassFactory = iBlur3FactoryGlass;",
    )
    _patch_eol_variants(
        path,
        [
            """        tabsView.setBackground(tabsViewBackground);

        BlurredBackgroundDrawableViewFactory iBlur3FactoryFade"""
        ],
        """        tabsView.setBackground(tabsViewBackground);
        ColgramAeroStyler.styleMainTabsDock(tabsView);

        BlurredBackgroundDrawableViewFactory iBlur3FactoryFade""",
        "MainTabsActivity.createView styleMainTabsDock",
        eol_patch_fn=eol_patch_fn,
        marker="ColgramAeroStyler.styleMainTabsDock(tabsView);",
    )
    _patch_eol_variants(
        path,
        [
            """        colgramBarController.attach(
                context,
                contentView,
                tabsViewWrapper,
                tabsView,
                tabsViewBackground,
                colgramGlassFactory,
                viewPager,
                resourceProvider,
                MainTabsActivity::indexToPosition,
                () -> {
                    checkUi_tabsPosition();
                    checkUi_fadeView();
                });
        checkUi_callTabVisible(getUserConfig().showCallsTab, false);""",
            """        updateLayoutWrapper = new UpdateLayoutWrapper(context);
        contentView.addView(updateLayoutWrapper, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));

        colgramBarController.attach(
                context,
                contentView,
                tabsViewWrapper,
                tabsView,
                tabsViewBackground,
                colgramGlassFactory,
                viewPager,
                resourceProvider,
                MainTabsActivity::indexToPosition,
                () -> {
                    checkUi_tabsPosition();
                    checkUi_fadeView();
                });""",
            """        updateLayoutWrapper = new UpdateLayoutWrapper(context);
        contentView.addView(updateLayoutWrapper, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));

        rebuildColgramBottomDock();""",
            """        updateLayoutWrapper = new UpdateLayoutWrapper(context);
        contentView.addView(updateLayoutWrapper, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));""",
        ],
        (
            """        colgramBarController.attach(
                context,
                contentView,
                tabsViewWrapper,
                tabsView,
                tabsViewBackground,
                colgramGlassFactory,
                viewPager,
                resourceProvider,
                this::indexToPosition,
                () -> {
                    checkUi_tabsPosition();
                    checkUi_fadeView();
                });
        checkUi_optionalTabsVisible(false);"""
            if is_tg1346 and "checkUi_callTabVisible(getUserConfig().showCallsTab, false);" in _read_norm(path)[0]
            else f"""        updateLayoutWrapper = new UpdateLayoutWrapper(context);
        contentView.addView(updateLayoutWrapper, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));

        colgramBarController.attach(
                context,
                contentView,
                tabsViewWrapper,
                tabsView,
                tabsViewBackground,
                colgramGlassFactory,
                viewPager,
                resourceProvider,
                {_idx_mapper_ref},
                () -> {{
                    checkUi_tabsPosition();
                    checkUi_fadeView();
                }});
        {"checkUi_optionalTabsVisible(false);" if is_tg1346 else "checkUi_callTabVisible(getUserConfig().showCallsTab, false);"}"""
        ),
        "MainTabsActivity.createView attach colgramBarController and sync call tab",
        eol_patch_fn=eol_patch_fn,
        marker="this::indexToPosition," if is_tg1346 else "                });\n        checkUi_callTabVisible(getUserConfig().showCallsTab, false);",
    )

    # 5b. Remove redundant pre-attach checkUi_callTabVisible / checkUi_optionalTabsVisible before colgramBarController.attach
    _patch_eol_variants(
        path,
        [
            """            tabsView.addView(tabs[index]);
            tabsView.setViewVisible(view, true, false);
        }
        checkUi_optionalTabsVisible(false);

        selectTab(viewPager.getCurrentPosition(), false);""",
            """            tabsView.addView(tabs[index]);
            tabsView.setViewVisible(view, true, false);
        }
        checkUi_callTabVisible(getUserConfig().showCallsTab, false);

        selectTab(viewPager.getCurrentPosition(), false);""",
        ],
        """            tabsView.addView(tabs[index]);
            tabsView.setViewVisible(view, true, false);
        }

        selectTab(viewPager.getCurrentPosition(), false);""",
        "MainTabsActivity.createView remove redundant pre-attach checkUi_callTabVisible",
        eol_patch_fn=eol_patch_fn,
        marker="""            tabsView.addView(tabs[index]);
            tabsView.setViewVisible(view, true, false);
        }

        selectTab(viewPager.getCurrentPosition(), false);""",
    )

    # 5c. openCallsSelector bidirectional sync with ColgramBottomBarConfig "calls" without hiding Settings
    _patch_eol_variants(
        path,
        [
            """        o.add(R.drawable.msg_archive_hide, getString(R.string.HideCallTab), () -> {
            getUserConfig().setShowCallsTab(false);
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.callTabsVisibleToggled);
        });""",
            """        if (getUserConfig().showCallsTab) {
            o.add(R.drawable.msg_archive_hide, getString(R.string.HideCallTab), () -> {
                getUserConfig().setShowCallsTab(false);
                checkUi_callTabVisible(false, true);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.callTabsVisibleToggled);
            });
        } else {
            o.add(R.drawable.menu_add_tab_24, getString(R.string.GroupCallShowInMainTabs), () -> {
                getUserConfig().setShowCallsTab(true);
                checkUi_callTabVisible(true, true);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.callTabsVisibleToggled);
            });
        }""",
        ],
        """        final boolean colgramCallsShown = ColgramBottomBarConfig.isNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_CALLS);
        if (colgramCallsShown) {
            o.add(R.drawable.msg_archive_hide, getString(R.string.HideCallTab), () -> {
                getUserConfig().setShowCallsTab(false);
                ColgramBottomBarConfig.setNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_CALLS, false);
                checkOptionalTabs();
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.callTabsVisibleToggled);
            });
        } else {
            o.add(R.drawable.menu_add_tab_24, getString(R.string.GroupCallShowInMainTabs), () -> {
                getUserConfig().setShowCallsTab(true);
                ColgramBottomBarConfig.setNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_CALLS, true);
                checkOptionalTabs();
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.callTabsVisibleToggled);
            });
        }""" if is_tg1346 else """        final boolean colgramCallsShown = ColgramBottomBarConfig.isNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_CALLS);
        if (colgramCallsShown) {
            o.add(R.drawable.msg_archive_hide, getString(R.string.HideCallTab), () -> {
                getUserConfig().setShowCallsTab(false);
                ColgramBottomBarConfig.setNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_CALLS, false);
                checkUi_callTabVisible(false, true);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.callTabsVisibleToggled);
            });
        } else {
            o.add(R.drawable.menu_add_tab_24, getString(R.string.GroupCallShowInMainTabs), () -> {
                getUserConfig().setShowCallsTab(true);
                ColgramBottomBarConfig.setNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_CALLS, true);
                checkUi_callTabVisible(true, true);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.callTabsVisibleToggled);
            });
        }""",
        "MainTabsActivity.openCallsSelector bidirectional sync with ColgramBottomBarConfig",
        eol_patch_fn=eol_patch_fn,
        marker="final boolean colgramCallsShown = ColgramBottomBarConfig.isNativeTabEnabled(",
    )

    # 6. openFolder() uses projected positionChats() / POSITION_CHATS
    _patch_eol_variants(
        path,
        [
            """        if (viewPager.getCurrentPosition() == positionChats() && dialogsActivity != null) {
            dialogsActivity.scrollToFolder(folderId);
        } else {
            if (dialogsActivity == null) {
                prepareDialogsActivity(null);
            }
            pendingFolderId = folderId;
            selectTab(positionChats(), true);
            viewPager.scrollToPosition(positionChats());
        }""",
            """        if (viewPager.getCurrentPosition() == POSITION_CHATS && dialogsActivity != null) {
            dialogsActivity.scrollToFolder(folderId);
        } else {
            if (dialogsActivity == null) {
                prepareDialogsActivity(null);
            }
            pendingFolderId = folderId;
            selectTab(POSITION_CHATS, true);
            viewPager.scrollToPosition(POSITION_CHATS);
        }""",
        ],
        """        final int chatsPos = colgramBarController.toActivePosition(positionChats());
        if (chatsPos < 0) {
            return;
        }
        if (viewPager.getCurrentPosition() == chatsPos && dialogsActivity != null) {
            dialogsActivity.scrollToFolder(folderId);
        } else {
            if (dialogsActivity == null) {
                prepareDialogsActivity(null);
            }
            pendingFolderId = folderId;
            colgramBarController.onUserSelectTab(chatsPos, true);
            selectTab(chatsPos, true);
            viewPager.scrollToPosition(chatsPos);
        }""",
        "MainTabsActivity.openFolder projected chatsPos",
        eol_patch_fn=eol_patch_fn,
        marker="final int chatsPos = colgramBarController.toActivePosition(positionChats());",
    )

    # 7. onViewPagerScrollEnd() uses projected active positions with >= 0 guards (decoupled POSITION_CALLS)
    _patch_eol_variants(
        path,
        [
            """            final int currentPosition = viewPager.getCurrentPosition();
            checkReplacedFragments(true);
            if (currentPosition != POSITION_PROFILE) {
                dropFragmentAtPosition(POSITION_PROFILE);
            }
            if (pendingFolderId != null && currentPosition == positionChats() && dialogsActivity != null) {
                dialogsActivity.scrollToFolder(pendingFolderId);
                pendingFolderId = null;
            }""",
            """            final int currentPosition = viewPager.getCurrentPosition();
            final int callsOrSettingsPos = colgramBarController.toActivePosition(POSITION_CALLS_OR_SETTINGS);
            if (callsOrSettingsPos >= 0 && currentPosition != callsOrSettingsPos && dropCallsFragmentAfterPageScroll) {
                dropFragmentAtPosition(callsOrSettingsPos);
                dropCallsFragmentAfterPageScroll = false;
            }
            final int profilePos = colgramBarController.toActivePosition(POSITION_PROFILE);
            if (profilePos >= 0 && currentPosition != profilePos) {
                dropFragmentAtPosition(profilePos);
            }
            final int chatsPos = colgramBarController.toActivePosition(POSITION_CHATS);
            if (pendingFolderId != null && chatsPos >= 0 && currentPosition == chatsPos && dialogsActivity != null) {
                dialogsActivity.scrollToFolder(pendingFolderId);
                pendingFolderId = null;
            }""",
            """            final int currentPosition = viewPager.getCurrentPosition();
            if (currentPosition != POSITION_CALLS_OR_SETTINGS && dropCallsFragmentAfterPageScroll) {
                dropFragmentAtPosition(POSITION_CALLS_OR_SETTINGS);
                dropCallsFragmentAfterPageScroll = false;
            }
            if (currentPosition != POSITION_PROFILE) {
                dropFragmentAtPosition(POSITION_PROFILE);
            }
            if (pendingFolderId != null && currentPosition == POSITION_CHATS && dialogsActivity != null) {
                dialogsActivity.scrollToFolder(pendingFolderId);
                pendingFolderId = null;
            }""",
        ],
        """            final int currentPosition = viewPager.getCurrentPosition();
            checkReplacedFragments(true);
            final int profilePos = colgramBarController.toActivePosition(POSITION_PROFILE);
            if (profilePos >= 0 && currentPosition != profilePos) {
                dropFragmentAtPosition(profilePos);
            }
            final int chatsPos = colgramBarController.toActivePosition(positionChats());
            if (pendingFolderId != null && chatsPos >= 0 && currentPosition == chatsPos && dialogsActivity != null) {
                dialogsActivity.scrollToFolder(pendingFolderId);
                pendingFolderId = null;
            }""" if is_tg1346 else """            final int currentPosition = viewPager.getCurrentPosition();
            final int callsPos = colgramBarController.toActivePosition(POSITION_CALLS);
            if (callsPos >= 0 && currentPosition != callsPos && dropCallsFragmentAfterPageScroll) {
                dropFragmentAtPosition(callsPos);
                dropCallsFragmentAfterPageScroll = false;
            }
            final int profilePos = colgramBarController.toActivePosition(POSITION_PROFILE);
            if (profilePos >= 0 && currentPosition != profilePos) {
                dropFragmentAtPosition(profilePos);
            }
            final int chatsPos = colgramBarController.toActivePosition(POSITION_CHATS);
            if (pendingFolderId != null && chatsPos >= 0 && currentPosition == chatsPos && dialogsActivity != null) {
                dialogsActivity.scrollToFolder(pendingFolderId);
                pendingFolderId = null;
            }""",
        "MainTabsActivity.onViewPagerScrollEnd projected drop/scroll with POSITION_CALLS",
        eol_patch_fn=eol_patch_fn,
        marker="final int profilePos = colgramBarController.toActivePosition(POSITION_PROFILE);\n            if (profilePos >= 0 && currentPosition != profilePos) {\n                dropFragmentAtPosition(profilePos);\n            }\n            final int chatsPos = colgramBarController.toActivePosition(positionChats());" if is_tg1346 else "final int callsPos = colgramBarController.toActivePosition(POSITION_CALLS);",
    )

    # 8. getFragmentsCount(), getStartPosition(), prepareDialogsActivity(), createBaseFragmentAt()
    _patch_eol_variants(
        path,
        [
            """    @Override
    protected int getFragmentsCount() {
        return TABS_COUNT;
    }

    @Override
    protected int getStartPosition() {
        return positionChats();
    }""",
            """    @Override
    protected int getFragmentsCount() {
        return TABS_COUNT;
    }

    @Override
    protected int getStartPosition() {
        return POSITION_CHATS;
    }""",
        ],
        """    @Override
    protected int getFragmentsCount() {
        return colgramBarController.getActiveFragmentsCount(TABS_COUNT);
    }

    @Override
    protected int getStartPosition() {
        return colgramBarController.getStartActivePosition(positionChats());
    }""",
        "MainTabsActivity.getFragmentsCount and getStartPosition projection",
        eol_patch_fn=eol_patch_fn,
        marker="return colgramBarController.getActiveFragmentsCount(TABS_COUNT);",
    )
    _patch_eol_variants(
        path,
        [
            """        dialogsActivity.setMainTabsActivityController(new MainTabsActivityControllerImpl());
        putFragmentAtPosition(positionChats(), dialogsActivity);""",
            """        dialogsActivity.setMainTabsActivityController(new MainTabsActivityControllerImpl());
        putFragmentAtPosition(POSITION_CHATS, dialogsActivity);""",
        ],
        """        dialogsActivity.setMainTabsActivityController(new MainTabsActivityControllerImpl());
        putFragmentAtPosition(colgramBarController.getStartActivePosition(positionChats()), dialogsActivity);""",
        "MainTabsActivity.prepareDialogsActivity projected start pos",
        eol_patch_fn=eol_patch_fn,
        marker="putFragmentAtPosition(colgramBarController.getStartActivePosition(positionChats()), dialogsActivity);",
    )
    _patch_eol_variants(
        path,
        [
            """    @Override
    protected BaseFragment createBaseFragmentAt(int position) {
        if (position == positionNewsOrContacts()) {""",
            """    @Override
    protected BaseFragment createBaseFragmentAt(int position) {
        if (position == POSITION_CONTACTS) {""",
        ],
        """    @Override
    protected BaseFragment createBaseFragmentAt(int position) {
        final int origPosition = colgramBarController.toOriginalPagerPosition(position);
        position = origPosition >= 0 ? origPosition : position;
        if (position == POSITION_NEWS) {
            if (newsTabShown) {
                return new NewsActivity();
            }
            Bundle args = new Bundle();
            args.putBoolean("hasMainTabs", true);
            return new ColgramNewsFeedActivity(args);
        } else if (position == POSITION_CONTACTS) {""" if is_tg1346 else """    @Override
    protected BaseFragment createBaseFragmentAt(int position) {
        final int origPosition = colgramBarController.toOriginalPagerPosition(position);
        position = origPosition >= 0 ? origPosition : position;
        if (position == POSITION_CONTACTS) {""",
        "MainTabsActivity.createBaseFragmentAt reverse projection",
        eol_patch_fn=eol_patch_fn,
        marker="final int origPosition = colgramBarController.toOriginalPagerPosition(position);",
    )
    norm_after_proj, _ = _read_norm(path)
    if "POSITION_NEWS" in norm_after_proj and not is_tg1346:
        _patch_eol_variants(
            path,
            [
                """    @Override
    protected BaseFragment createBaseFragmentAt(int position) {
        final int origPosition = colgramBarController.toOriginalPagerPosition(position);
        position = origPosition >= 0 ? origPosition : position;
        if (position == POSITION_CONTACTS) {"""
            ],
            """    @Override
    protected BaseFragment createBaseFragmentAt(int position) {
        final int origPosition = colgramBarController.toOriginalPagerPosition(position);
        position = origPosition >= 0 ? origPosition : position;
        if (position == POSITION_NEWS) {
            Bundle args = new Bundle();
            args.putBoolean("hasMainTabs", true);
            return new ColgramNewsFeedActivity(args);
        } else if (position == POSITION_CONTACTS) {""",
            "MainTabsActivity.createBaseFragmentAt instantiate ColgramNewsFeedActivity for POSITION_NEWS",
            eol_patch_fn=eol_patch_fn,
            marker="return new ColgramNewsFeedActivity(args);",
        )

    # 8b. Decouple POSITION_SETTINGS and POSITION_CALLS in createBaseFragmentAt
    _patch_eol_variants(
        path,
        [
            """            Bundle args = new Bundle();
            args.putBoolean("needPhonebook", true);
            args.putBoolean("needFinishFragment", false);
            args.putBoolean("hasMainTabs", true);
            return new ContactsActivity(args);
        } else if (position == POSITION_CALLS_OR_SETTINGS) {
            if (callsTabShown) {
                Bundle args = new Bundle();
                args.putBoolean("needFinishFragment", false);
                args.putBoolean("hasMainTabs", true);
                return new CallLogActivity(args);
            }
            Bundle args = new Bundle();
            args.putBoolean("hasMainTabs", true);
            return new SettingsActivity(args);""" if is_tg1346 else """        } else if (position == POSITION_CALLS_OR_SETTINGS) {
            if (getUserConfig().showCallsTab) {
                Bundle args = new Bundle();
                args.putBoolean("needFinishFragment", false);
                args.putBoolean("hasMainTabs", true);
                return new CallLogActivity(args);
            }
            Bundle args = new Bundle();
            args.putBoolean("hasMainTabs", true);
            return new SettingsActivity(args);"""
        ],
        """            Bundle args = new Bundle();
            args.putBoolean("needPhonebook", true);
            args.putBoolean("needFinishFragment", false);
            args.putBoolean("hasMainTabs", true);
            return new ContactsActivity(args);
        } else if (position == POSITION_SETTINGS) {
            Bundle args = new Bundle();
            args.putBoolean("hasMainTabs", true);
            return new SettingsActivity(args);
        } else if (position == POSITION_CALLS) {
            Bundle args = new Bundle();
            args.putBoolean("needFinishFragment", false);
            args.putBoolean("hasMainTabs", true);
            return new CallLogActivity(args);""" if is_tg1346 else """        } else if (position == POSITION_SETTINGS) {
            Bundle args = new Bundle();
            args.putBoolean("hasMainTabs", true);
            return new SettingsActivity(args);
        } else if (position == POSITION_CALLS) {
            Bundle args = new Bundle();
            args.putBoolean("needFinishFragment", false);
            args.putBoolean("hasMainTabs", true);
            return new CallLogActivity(args);""",
        "MainTabsActivity.createBaseFragmentAt separate POSITION_SETTINGS and POSITION_CALLS",
        eol_patch_fn=eol_patch_fn,
        marker="} else if (position == POSITION_CALLS) {",
    )
    if is_tg1346:
        # Remove the dead 13.4.6 newsTabShown branch inside POSITION_CONTACTS since POSITION_NEWS handles it above.
        _patch_eol_variants(
            path,
            [
                """        } else if (position == POSITION_CONTACTS) {
            if (newsTabShown) {
                return new NewsActivity();
            }"""
            ],
            """        } else if (position == POSITION_CONTACTS) {
            // colgram-cg83-contacts-no-news-dup""",
            "MainTabsActivity.createBaseFragmentAt remove duplicate newsTabShown branch in POSITION_CONTACTS",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg83-contacts-no-news-dup",
        )
        _patch_eol_variants(
            path,
            [
                """        if (fragmentView == null || viewPager == null) {
            // no views: the pager made with them binds the new page
            for (int position = 0; position < replaceFragmentAtPosition.length; position++) {
                if (replaceFragmentAtPosition[position]) {
                    dropFragmentAtPosition(position);
                    replaceFragmentAtPosition[position] = false;
                }
            }
            return;
        }
        if (viewPager.isTouch() || viewPager.isManualScrolling() || viewPager.getViewPages()[1] != null) {
            return;
        }
        final int currentPosition = viewPager.getCurrentPosition();
        for (int position = 0; position < replaceFragmentAtPosition.length; position++) {
            if (!replaceFragmentAtPosition[position]) {
                continue;
            }
            if (currentPosition != position) {
                dropFragmentAtPosition(position);
                replaceFragmentAtPosition[position] = false;
            } else if (fromScrollEnd) {
                // the pager is still ending its scroll: it starts the next one after that
                AndroidUtilities.runOnUIThread(() -> checkReplacedFragments(false));
            } else {
                viewPager.scrollToPosition(positionChats());
                selectTab(positionChats(), true);
            }
        }"""
            ],
            """        // colgram-cg83-projected-replaced-fragments
        if (fragmentView == null || viewPager == null) {
            // no views: the pager made with them binds the new page
            for (int position = 0; position < replaceFragmentAtPosition.length; position++) {
                if (replaceFragmentAtPosition[position]) {
                    final int activePos = colgramBarController != null ? colgramBarController.toActivePosition(position) : position;
                    if (activePos >= 0) {
                        dropFragmentAtPosition(activePos);
                    }
                    replaceFragmentAtPosition[position] = false;
                }
            }
            return;
        }
        if (viewPager.isTouch() || viewPager.isManualScrolling() || viewPager.getViewPages()[1] != null) {
            return;
        }
        final int currentPosition = viewPager.getCurrentPosition();
        final int chatsActivePos = colgramBarController != null ? colgramBarController.toActivePosition(positionChats()) : positionChats();
        for (int position = 0; position < replaceFragmentAtPosition.length; position++) {
            if (!replaceFragmentAtPosition[position]) {
                continue;
            }
            final int activePos = colgramBarController != null ? colgramBarController.toActivePosition(position) : position;
            if (activePos < 0) {
                replaceFragmentAtPosition[position] = false;
            } else if (currentPosition != activePos) {
                dropFragmentAtPosition(activePos);
                replaceFragmentAtPosition[position] = false;
            } else if (fromScrollEnd) {
                // the pager is still ending its scroll: it starts the next one after that
                AndroidUtilities.runOnUIThread(() -> checkReplacedFragments(false));
            } else if (chatsActivePos >= 0) {
                viewPager.scrollToPosition(chatsActivePos);
                selectTab(chatsActivePos, true);
            }
        }""",
            "MainTabsActivity.checkReplacedFragments project active positions",
            eol_patch_fn=eol_patch_fn,
            marker="// colgram-cg83-projected-replaced-fragments",
        )

    # 9. selectTab() and setGestureSelectedOverride()
    _patch_eol_variants(
        path,
        [
            """        for (int a = 0; a < tabs.length; a++) {
            GlassTabView tab = tabs[a];
            if (tab != null) {
                tab.setSelected(indexToPosition(a) == position, animated);
            }
        }
        if (animated && colgramDockPager != null && colgramDockPager.getVisibility() == View.VISIBLE
                && colgramDockPager.getCurrentPage() != 0) {
            colgramDockPager.setCurrentPage(0, true);
        }""",
            """        for (int a = 0; a < tabs.length; a++) {
            tabs[a].setSelected(indexToPosition(a) == position, animated);
        }""",
        ],
        """        for (int a = 0; a < tabs.length; a++) {
            GlassTabView tab = tabs[a];
            if (tab != null) {
                final int tabActivePos = colgramBarController.toActivePosition(indexToPosition(a));
                tab.setSelected(tabActivePos >= 0 && tabActivePos == position, animated);
            }
        }""",
        "MainTabsActivity.selectTab projected activePos without per-frame dock snap",
        eol_patch_fn=eol_patch_fn,
        marker="final int tabActivePos = colgramBarController.toActivePosition(indexToPosition(a));",
    )
    _patch_eol_variants(
        path,
        [
            """        for (int index = 0; index < tabs.length; index++) {
            if (tabs[index] == null) {
                continue;
            }
            final int position = indexToPosition(index);
            final float visibility = Math.max(0, 1f - Math.abs(position - animatedPosition));
            tabs[index].setGestureSelectedOverride(visibility, allow);
        }""",
            """        for (int index = 0; index < tabs.length; index++) {
            final int position = indexToPosition(index);
            final float visibility = Math.max(0, 1f - Math.abs(position - animatedPosition));
            tabs[index].setGestureSelectedOverride(visibility, allow);
        }""",
        ],
        """        for (int index = 0; index < tabs.length; index++) {
            if (tabs[index] == null) {
                continue;
            }
            final int position = colgramBarController.toActivePosition(indexToPosition(index));
            if (position < 0) {
                tabs[index].setGestureSelectedOverride(0f, false);
                continue;
            }
            final float visibility = Math.max(0, 1f - Math.abs(position - animatedPosition));
            tabs[index].setGestureSelectedOverride(visibility, allow);
        }""",
        "MainTabsActivity.setGestureSelectedOverride projected position",
        eol_patch_fn=eol_patch_fn,
        marker="final int position = colgramBarController.toActivePosition(indexToPosition(index));",
    )

    # 10. callTabsVisibleToggled / checkOptionalTabs, onFragmentCreate, onFragmentDestroy
    if is_tg1346:
        _patch_eol_variants(
            path,
            [
                """        } else if (id == NotificationCenter.appConfigUpdated || id == NotificationCenter.currentUserPremiumStatusChanged) {
            colgramBarController.onDynamicTabsUpdated();
        } else if (id == NotificationCenter.appConfigUpdated || id == NotificationCenter.currentUserPremiumStatusChanged || id == NotificationCenter.callTabsVisibleToggled) {
            checkOptionalTabs(); // news_feed changed (or Premium, for "premium"), or the user's Calls tab
        }""",
                """        } else if (id == NotificationCenter.appConfigUpdated || id == NotificationCenter.currentUserPremiumStatusChanged || id == NotificationCenter.callTabsVisibleToggled) {
            checkOptionalTabs(); // news_feed changed (or Premium, for "premium"), or the user's Calls tab
        }""",
            ],
            """        } else if (id == NotificationCenter.appConfigUpdated || id == NotificationCenter.currentUserPremiumStatusChanged || id == NotificationCenter.callTabsVisibleToggled) {
            if (id == NotificationCenter.callTabsVisibleToggled) {
                ColgramBottomBarConfig.setNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_CALLS, getUserConfig().showCallsTab);
            }
            checkOptionalTabs();
            colgramBarController.onDynamicTabsUpdated();
        }""",
            "MainTabsActivity.callTabsVisibleToggled sync POSITION_CALLS without hiding Settings",
            eol_patch_fn=eol_patch_fn,
            marker="ColgramBottomBarConfig.setNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_CALLS, getUserConfig().showCallsTab);\n            }\n            checkOptionalTabs();",
        )
        # In 13.4.6 ColgramBottomBarController is the sole projection owner: do NOT swapFragmentPositions(0,1)
        _patch_eol_variants(
            path,
            [
                """        newsTabShown = news;
        callsTabShown = calls;
        if (newsChanged) {
            // Chats and the page that was News or Contacts change places, each with its fragment (Chats keeps its state
            // and stays on screen if it was); then that page, of the wrong kind now, is replaced as Calls or Settings is.
            swapFragmentPositions(0, 1);
            final boolean replaceFirst = replaceFragmentAtPosition[0];
            replaceFragmentAtPosition[0] = replaceFragmentAtPosition[1];
            replaceFragmentAtPosition[1] = replaceFirst;
            replaceFragmentAtPosition[positionNewsOrContacts()] = true;
        }
        if (callsChanged) replaceFragmentAtPosition[POSITION_CALLS_OR_SETTINGS] = true;
        if (fragmentView != null && tabsView != null) {
            checkUi_optionalTabsVisible(fragmentView.isAttachedToWindow());
            checkContactsTabBadge();
            if (newsChanged) selectTab(viewPager.getCurrentPosition(), false);
        }
        checkReplacedFragments(false);"""
            ],
            """        newsTabShown = news;
        callsTabShown = calls;
        if (newsChanged) {
            replaceFragmentAtPosition[POSITION_NEWS] = true;
            replaceFragmentAtPosition[POSITION_CONTACTS] = true;
        }
        if (callsChanged) {
            replaceFragmentAtPosition[POSITION_CALLS] = true;
        }
        if (fragmentView != null && tabsView != null) {
            checkUi_optionalTabsVisible(fragmentView.isAttachedToWindow());
            checkContactsTabBadge();
            if (newsChanged) selectTab(viewPager.getCurrentPosition(), false);
        }
        checkReplacedFragments(false);""",
            "MainTabsActivity.checkOptionalTabs keep Colgram 6-slot ownership (no swapFragmentPositions)",
            eol_patch_fn=eol_patch_fn,
            marker="replaceFragmentAtPosition[POSITION_NEWS] = true;",
        )
    else:
        _patch_eol_variants(
            path,
            [
                """        } else if (id == NotificationCenter.callTabsVisibleToggled) {
            final boolean callTabsVisible = getUserConfig().showCallsTab;
            checkUi_callTabVisible(callTabsVisible, true);
            final int callsOrSettingsActivePos = colgramBarController.toActivePosition(POSITION_CALLS_OR_SETTINGS);
            final int chatsActivePos = colgramBarController.getStartActivePosition(POSITION_CHATS);
            if (callsOrSettingsActivePos >= 0 && viewPager != null && viewPager.getCurrentPosition() == callsOrSettingsActivePos) {
                viewPager.scrollToPosition(chatsActivePos);
                selectTab(chatsActivePos, true);
                dropCallsFragmentAfterPageScroll = true;
            } else if (callsOrSettingsActivePos >= 0) {
                dropFragmentAtPosition(callsOrSettingsActivePos);
            }""",
                """        } else if (id == NotificationCenter.callTabsVisibleToggled) {
            final boolean callTabsVisible = getUserConfig().showCallsTab;
            checkUi_callTabVisible(callTabsVisible, true);
            if (viewPager != null && viewPager.getCurrentPosition() == POSITION_CALLS_OR_SETTINGS) {
                viewPager.scrollToPosition(POSITION_CHATS);
                selectTab(POSITION_CHATS, true);
                dropCallsFragmentAfterPageScroll = true;
            } else {
                dropFragmentAtPosition(POSITION_CALLS_OR_SETTINGS);
            }""",
            ],
            """        } else if (id == NotificationCenter.callTabsVisibleToggled) {
            final boolean callTabsVisible = getUserConfig().showCallsTab;
            ColgramBottomBarConfig.setNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_CALLS, callTabsVisible);
            checkUi_callTabVisible(callTabsVisible, true);
            final int callsActivePos = colgramBarController.toActivePosition(POSITION_CALLS);
            final int chatsActivePos = colgramBarController.getStartActivePosition(POSITION_CHATS);
            if (!callTabsVisible && callsActivePos >= 0 && viewPager != null && viewPager.getCurrentPosition() == callsActivePos) {
                viewPager.scrollToPosition(chatsActivePos);
                selectTab(chatsActivePos, true);
                dropCallsFragmentAfterPageScroll = true;
            } else if (!callTabsVisible && callsActivePos >= 0) {
                dropFragmentAtPosition(callsActivePos);
            }""",
            "MainTabsActivity.callTabsVisibleToggled sync POSITION_CALLS without hiding Settings",
            eol_patch_fn=eol_patch_fn,
            marker="final int callsActivePos = colgramBarController.toActivePosition(POSITION_CALLS);",
        )
    _patch_eol_variants(
        path,
        [
            """    @Override
    public boolean onFragmentCreate() {
        ColgramBottomBarConfig.addChangeListener(colgramBottomBarListener);
        observersGroup = NotificationCenter.getInstance(currentAccount)""",
            """    @Override
    public boolean onFragmentCreate() {
        observersGroup = NotificationCenter.getInstance(currentAccount)""",
        ],
        """    @Override
    public boolean onFragmentCreate() {
        colgramBarController.registerListener();
        observersGroup = NotificationCenter.getInstance(currentAccount)""",
        "MainTabsActivity.onFragmentCreate register controller",
        eol_patch_fn=eol_patch_fn,
        marker="colgramBarController.registerListener();",
    )
    norm_obs, _ = _read_norm(path)
    if ".add(NotificationCenter.contactsPermissionBadgeCheck)" in norm_obs:
        _patch_eol_variants(
            path,
            [
                """            .add(NotificationCenter.contactsPermissionBadgeCheck)
            .addGlobal(NotificationCenter.appUpdateAvailable)"""
            ],
            """            .add(NotificationCenter.contactsPermissionBadgeCheck)
            .add(NotificationCenter.appConfigUpdated)
            .add(NotificationCenter.currentUserPremiumStatusChanged)
            .addGlobal(NotificationCenter.appUpdateAvailable)""",
            "MainTabsActivity.onFragmentCreate observe appConfigUpdated and premium status",
            eol_patch_fn=eol_patch_fn,
            marker=".add(NotificationCenter.appConfigUpdated)",
        )
    if "id == NotificationCenter.contactsPermissionBadgeCheck" in norm_obs:
        _patch_eol_variants(
            path,
            [
                """        } else if (id == NotificationCenter.contactsPermissionBadgeCheck) {
            checkContactsTabBadge();
        }"""
            ],
            """        } else if (id == NotificationCenter.contactsPermissionBadgeCheck) {
            checkContactsTabBadge();
        } else if (id == NotificationCenter.appConfigUpdated || id == NotificationCenter.currentUserPremiumStatusChanged) {
            colgramBarController.onDynamicTabsUpdated();
        }""",
            "MainTabsActivity.didReceivedNotification trigger dynamic tab rediscovery",
            eol_patch_fn=eol_patch_fn,
            marker="colgramBarController.onDynamicTabsUpdated();",
        )
    _patch_eol_variants(
        path,
        [
            """    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        ColgramBottomBarConfig.removeChangeListener(colgramBottomBarListener);
        colgramExtraTabHolders.clear();
        if (accountSwitchHint != null) {""",
            """    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        if (accountSwitchHint != null) {""",
            """    @Override
    public void onFragmentDestroy() {
        ColgramBottomBarConfig.removeChangeListener(colgramBottomBarListener);
        colgramExtraTabHolders.clear();
        if (accountSwitchHint != null) {""",
            """    @Override
    public void onFragmentDestroy() {
        if (accountSwitchHint != null) {""",
        ],
        """    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        colgramBarController.detach();
        if (accountSwitchHint != null) {""" if is_tg1346 else """    @Override
    public void onFragmentDestroy() {
        colgramBarController.detach();
        if (accountSwitchHint != null) {""",
        "MainTabsActivity.onFragmentDestroy detach controller",
        eol_patch_fn=eol_patch_fn,
        marker="colgramBarController.detach();\n        if (accountSwitchHint != null) {",
    )

    # 11. checkUi_fadeView, checkUi_tabsPosition (factor > 0.99f!), checkUi_callTabVisible
    _patch_eol_variants(
        path,
        [
            """        final float animatedPosition = viewPager.getPositionAnimated();
        final float isProfile = 1f - MathUtils.clamp(Math.abs(POSITION_PROFILE - animatedPosition), 0, 1);"""
        ],
        """        final float animatedPosition = viewPager.getPositionAnimated();
        final float isProfile = colgramBarController.computeProfileFactor(animatedPosition, POSITION_PROFILE);""",
        "MainTabsActivity.checkUi_fadeView dynamic profile factor",
        eol_patch_fn=eol_patch_fn,
        marker="colgramBarController.computeProfileFactor(animatedPosition, POSITION_PROFILE);",
    )
    _patch_eol_variants(
        path,
        [
            """        tabsViewWrapper.setTranslationY(lerp(hiddenY, normalY, factor));
        final boolean multiPage = !ColgramBottomBarConfig.getEnabledIds().isEmpty() && colgramDockShell != null;
        if (multiPage) {
            tabsView.setClickable(true);
            tabsView.setEnabled(true);
            tabsView.setAlpha(1f);
            tabsView.setVisibility(View.VISIBLE);
            colgramDockShell.setClickable(factor > 0.99f);
            colgramDockShell.setEnabled(factor > 0.99f);
            colgramDockShell.setAlpha(factor);
            colgramDockShell.setVisibility(factor > 0 ? View.VISIBLE : View.GONE);
        } else {
            if (colgramDockShell != null) {
                colgramDockShell.setVisibility(View.GONE);
            }
            tabsView.setClickable(factor > 1);
            tabsView.setEnabled(factor > 1);
            tabsView.setAlpha(factor);
            tabsView.setVisibility(factor > 0 ? View.VISIBLE : View.GONE);
        }""",
            """        tabsViewWrapper.setTranslationY(lerp(hiddenY, normalY, factor));
        tabsView.setClickable(factor > 1);
        tabsView.setEnabled(factor > 1);
        tabsView.setAlpha(factor);
        tabsView.setVisibility(factor > 0 ? View.VISIBLE : View.GONE);""",
        ],
        """        tabsViewWrapper.setTranslationY(lerp(hiddenY, normalY, factor));
        colgramBarController.updateTabsPosition(factor);""",
        "MainTabsActivity.checkUi_tabsPosition delegate & fix factor > 0.99f",
        eol_patch_fn=eol_patch_fn,
        marker="colgramBarController.updateTabsPosition(factor);",
    )
    if is_tg1346:
        _patch_eol_variants(
            path,
            [
                """    private void checkUi_optionalTabsVisible(boolean animated) {
        if (tabsView != null) {
            tabsView.setViewVisible(tabs[INDEX_NEWS], newsTabShown, animated);
            tabsView.setViewVisible(tabs[INDEX_CONTACTS], !newsTabShown, animated);
            tabsView.setViewVisible(tabs[INDEX_SETTINGS], !callsTabShown, animated);
            tabsView.setViewVisible(tabs[INDEX_CALLS], callsTabShown, animated);
        }
    }"""
            ],
            """    private void checkUi_optionalTabsVisible(boolean animated) {
        if (tabsView != null) {
            colgramBarController.applyCallTabVisibility(callsTabShown, animated);
        }
    }""",
            "MainTabsActivity.checkUi_optionalTabsVisible compose with Colgram native tab toggles",
            eol_patch_fn=eol_patch_fn,
            marker="colgramBarController.applyCallTabVisibility(callsTabShown, animated);",
        )
    else:
        _patch_eol_variants(
            path,
            [
                """    private void checkUi_callTabVisible(boolean callTabsVisible, boolean animated) {
        if (tabsView != null && tabs != null && tabs.length > INDEX_CALLS) {
            if (tabs[INDEX_SETTINGS] != null) {
                tabsView.setViewVisible(tabs[INDEX_SETTINGS], !callTabsVisible, animated);
            }
            if (tabs[INDEX_CALLS] != null) {
                tabsView.setViewVisible(tabs[INDEX_CALLS], callTabsVisible, animated);
            }
        }
    }"""
            ],
            """    private void checkUi_callTabVisible(boolean callTabsVisible, boolean animated) {
        if (tabsView != null) {
            colgramBarController.applyCallTabVisibility(callTabsVisible, animated);
        }
    }""",
            "MainTabsActivity.checkUi_callTabVisible compose with Colgram native tab toggles",
            eol_patch_fn=eol_patch_fn,
            marker="colgramBarController.applyCallTabVisibility(callTabsVisible, animated);",
        )

    # 12. showAccountChangeHint() & blur3_updateColors()
    _patch_eol_variants(
        path,
        [
            """                final View v = tabs[INDEX_PROFILE];
                final float dockOffsetX = (colgramDockShell != null && colgramDockShell.getVisibility() == View.VISIBLE)
                        ? (colgramDockShell.getX() + dp(DialogsActivity.MAIN_TABS_MARGIN))
                        : tabsView.getX();
                final float translate = (contentView.getWidth() - ((dockOffsetX + v.getX()) + v.getWidth()) + v.getWidth() / 2f) / AndroidUtilities.density;""",
            """                final View v = tabs[INDEX_PROFILE];
                final float translate = (contentView.getWidth() - ((tabsView.getX() + v.getX()) + v.getWidth()) + v.getWidth() / 2f) / AndroidUtilities.density;""",
        ],
        """                final View v = tabs[INDEX_PROFILE];
                if (v.getVisibility() != View.VISIBLE || !ColgramBottomBarConfig.isNativeTabEnabled("profile")) {
                    return;
                }
                final float dockOffsetX = colgramBarController.getDockHorizontalOffsetPx();
                final float translate = (contentView.getWidth() - ((dockOffsetX + v.getX()) + v.getWidth()) + v.getWidth() / 2f) / AndroidUtilities.density;""",
        "MainTabsActivity.showAccountChangeHint use colgramBarController offset",
        eol_patch_fn=eol_patch_fn,
        marker="final float dockOffsetX = colgramBarController.getDockHorizontalOffsetPx();",
    )
    _patch_eol_variants(
        path,
        [
            """        if (colgramDockBackground != null) {
            colgramDockBackground.updateColors();
        }
        if (colgramDockShell != null) {
            colgramDockShell.invalidate();
        }
        refreshColgramExtraTabsState();
        if (tabs != null) {""",
            """        if (tabsView != null) {
            tabsView.invalidate();
        }
        if (tabs != null) {""",
        ],
        """        if (tabsView != null) {
            tabsView.invalidate();
        }
        colgramBarController.onBlurColorsUpdated();
        if (tabs != null) {""",
        "MainTabsActivity.blur3_updateColors delegate colgramBarController",
        eol_patch_fn=eol_patch_fn,
        marker="colgramBarController.onBlurColorsUpdated();",
    )

    # 13. Strip 010 inline dock methods/classes cleanly (exact slice to EdgeToEdgeSupportMode)
    norm_final, _ = _read_norm(path)
    start_tok = "    private void rebuildColgramBottomDock() {"
    end_tok = "    @Override\n    public EdgeToEdgeSupportMode getEdgeToEdgeSupportMode() {"
    if start_tok in norm_final and end_tok in norm_final:
        s_idx = norm_final.index(start_tok)
        e_idx = norm_final.index(end_tok, s_idx)
        exact_slice = norm_final[s_idx:e_idx]
        if eol_patch_fn is not None:
            eol_patch_fn(path, exact_slice, "", "MainTabsActivity strip legacy inline 010 bottom dock")
        else:
            _patch_eol_variants(path, [exact_slice], "", "MainTabsActivity strip legacy inline 010 bottom dock")


def _patch_main_tabs_layout(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "MainTabsLayout.java"
    )
    if not os.path.isfile(path):
        return

    # 1. Adaptive minTotalWidthForTabs (after measureTabTexts updates visibleChildCount) + div-by-zero guard
    _patch_eol_variants(
        path,
        [
            """        final int maxTotalWidthForTabs = width - getPaddingLeft() - getPaddingRight();
        final int minTotalWidthForTabs = Math.min(dp(320), maxTotalWidthForTabs);

        int chosenPass = PASS_TEXT_SIZES_DP.length - 1;
        float lastMeasuredTextSize = -1;
        for (int pass = 0; pass < PASS_TEXT_SIZES_DP.length; pass++) {
            if (PASS_TEXT_SIZES_DP[pass] != lastMeasuredTextSize) {
                measureTabTexts(PASS_TEXT_SIZES_DP[pass]);
                lastMeasuredTextSize = PASS_TEXT_SIZES_DP[pass];
            }
            final int padding = dp(PASS_PADDINGS_DP[pass]);
            float total = 0;
            for (int a = 0, N = getChildCount(); a < N; a++) {
                if (!isViewVisible(getChildAt(a))) continue;
                final float withMargin = tabsTextWidth[a] + padding * 2;
                total += withMargin;
            }
            final boolean fits = total <= maxTotalWidthForTabs;
            if (fits || pass == PASS_TEXT_SIZES_DP.length - 1) {
                chosenPass = pass;
                break;
            }
        }

        applyPassTextSize(chosenPass);"""
        ],
        """        final int maxTotalWidthForTabs = width - getPaddingLeft() - getPaddingRight();

        int chosenPass = PASS_TEXT_SIZES_DP.length - 1;
        float lastMeasuredTextSize = -1;
        for (int pass = 0; pass < PASS_TEXT_SIZES_DP.length; pass++) {
            if (PASS_TEXT_SIZES_DP[pass] != lastMeasuredTextSize) {
                measureTabTexts(PASS_TEXT_SIZES_DP[pass]);
                lastMeasuredTextSize = PASS_TEXT_SIZES_DP[pass];
            }
            final int padding = dp(PASS_PADDINGS_DP[pass]);
            float total = 0;
            for (int a = 0, N = getChildCount(); a < N; a++) {
                if (!isViewVisible(getChildAt(a))) continue;
                final float withMargin = tabsTextWidth[a] + padding * 2;
                total += withMargin;
            }
            final boolean fits = total <= maxTotalWidthForTabs;
            if (fits || pass == PASS_TEXT_SIZES_DP.length - 1) {
                chosenPass = pass;
                break;
            }
        }

        applyPassTextSize(chosenPass);
        final int minTotalWidthForTabs = org.colgram.core.ColgramBottomBarPolicy.computeMinTotalWidthForTabsPx(
                visibleChildCount, maxTotalWidthForTabs, AndroidUtilities.density);""",
        "MainTabsLayout.onMeasure adaptive minTotalWidthForTabs",
        eol_patch_fn=eol_patch_fn,
        marker="ColgramBottomBarPolicy.computeMinTotalWidthForTabsPx",
    )

    _patch_eol_variants(
        path,
        [
            """        } else if (totalWidth < minTotalWidthForTabs) {
            final float growW = minTotalWidthForTabs - totalWidth;
            final float growP = growW / totalWeight;"""
        ],
        """        } else if (totalWidth < minTotalWidthForTabs && totalWeight > 0) {
            final float growW = minTotalWidthForTabs - totalWidth;
            final float growP = growW / totalWeight;""",
        "MainTabsLayout.onMeasure totalWeight div-by-zero guard",
        eol_patch_fn=eol_patch_fn,
        marker="else if (totalWidth < minTotalWidthForTabs && totalWeight > 0)",
    )

    # 2. Safe GlassTabView instanceof cast in checkVisualWidth()
    _patch_eol_variants(
        path,
        [
            """    private void checkVisualWidth() {
        for (int a = 0, N = getEntriesCount(); a < N; a++) {
            final ListAnimator.Entry<Holder> entry = getEntry(a);
            final float width = entry.getRectF().width();
            ((GlassTabView) entry.item.view).setVisualWidth(width);
        }
    }"""
        ],
        """    private void checkVisualWidth() {
        for (int a = 0, N = getEntriesCount(); a < N; a++) {
            final ListAnimator.Entry<Holder> entry = getEntry(a);
            final float width = entry.getRectF().width();
            if (entry.item != null && entry.item.view instanceof GlassTabView) {
                ((GlassTabView) entry.item.view).setVisualWidth(width);
            }
        }
    }""",
        "MainTabsLayout.checkVisualWidth instanceof GlassTabView guard",
        eol_patch_fn=eol_patch_fn,
        marker="entry.item.view instanceof GlassTabView",
    )

    # 3. Guard ACTION_CANCEL triggering spurious performClick via ClickHelper.onLongPressFinish
    _patch_eol_variants(
        path,
        [
            """    private final ClickHelper clickHelper = new ClickHelper(new ClickHelper.Delegate() {"""
        ],
        """    private boolean colgramTouchCancelled;

    private final ClickHelper clickHelper = new ClickHelper(new ClickHelper.Delegate() {""",
        "MainTabsLayout colgramTouchCancelled field",
        eol_patch_fn=eol_patch_fn,
        marker="private boolean colgramTouchCancelled;",
    )
    _patch_eol_variants(
        path,
        [
            """            if (lastLongSelectedView != null) {
                lastLongSelectedView.performClick();
            }
            lastLongSelectedView = null;"""
        ],
        """            if (lastLongSelectedView != null && !colgramTouchCancelled) {
                lastLongSelectedView.performClick();
            }
            colgramTouchCancelled = false;
            lastLongSelectedView = null;""",
        "MainTabsLayout.onLongPressFinish ignore cancelled swipe",
        eol_patch_fn=eol_patch_fn,
        marker="lastLongSelectedView != null && !colgramTouchCancelled",
    )
    _patch_eol_variants(
        path,
        [
            """    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        clickHelper.onTouchEvent(this, ev);
        return super.dispatchTouchEvent(ev);
    }"""
        ],
        """    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev != null) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                colgramTouchCancelled = false;
            } else if (action == MotionEvent.ACTION_CANCEL) {
                colgramTouchCancelled = true;
            }
        }
        clickHelper.onTouchEvent(this, ev);
        return super.dispatchTouchEvent(ev);
    }""",
        "MainTabsLayout.dispatchTouchEvent track ACTION_CANCEL",
        eol_patch_fn=eol_patch_fn,
        marker="colgramTouchCancelled = true;",
    )


def _patch_dialogs_activity(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "DialogsActivity.java"
    )
    if not os.path.isfile(path):
        return

    _patch_eol_variants(
        path,
        [
            """        if (getMessagesController().callsTabShown()) {
            io.add(R.drawable.msg_settings_old, getString(R.string.Settings), () -> {
                presentFragment(new SettingsActivity());
            });
        }""",
            """        if (getUserConfig().showCallsTab) {
            io.add(R.drawable.msg_settings_old, getString(R.string.Settings), () -> {
                presentFragment(new SettingsActivity());
            });
        }""",
        ],
        """        if (getMessagesController().callsTabShown() || !ColgramBottomBarConfig.isNativeTabEnabled("settings")) {
            io.add(R.drawable.msg_settings_old, getString(R.string.Settings), () -> {
                presentFragment(new SettingsActivity());
            });
        }""" if "callsTabShown()" in _read_norm(path)[0] else """        if (getUserConfig().showCallsTab || !ColgramBottomBarConfig.isNativeTabEnabled("settings")) {
            io.add(R.drawable.msg_settings_old, getString(R.string.Settings), () -> {
                presentFragment(new SettingsActivity());
            });
        }""",
        "DialogsActivity prevent Settings lockout when bottom-bar settings tab hidden",
        eol_patch_fn=eol_patch_fn,
        marker='!ColgramBottomBarConfig.isNativeTabEnabled("settings")',
    )


def apply(repo_path: str, patch_file_fn=None, eol_patch_fn=None) -> None:
    """Apply modular dynamic bottom-bar & CG36 chat-load patches cleanly and 2-pass idempotently."""
    _patch_glass_tab_view(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_main_tabs_activity(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_main_tabs_layout(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_dialogs_activity(repo_path, eol_patch_fn=eol_patch_fn)
    from cg36_chatload_patches import apply as apply_cg36_chatload_patches
    apply_cg36_chatload_patches(repo_path, eol_patch_fn=eol_patch_fn)

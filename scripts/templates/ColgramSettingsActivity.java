package org.telegram.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.widget.LinearLayout;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramBotSync;
import org.colgram.core.ColgramBuildFlags;
import org.colgram.core.ColgramCloak;
import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramDpiBypass;
import org.colgram.core.ColgramOperationGate;
import org.colgram.core.ColgramPremiumConfig;
import org.colgram.core.ColgramRouteEpoch;
import org.colgram.core.ColgramProxyDoctor;
import org.colgram.core.ColgramProxyManager;
import org.colgram.core.ColgramPostButtonsStore;
import org.colgram.core.ColgramSessionHygiene;
import org.colgram.core.ColgramSettingsBackup;
import org.colgram.core.ColgramShieldConfig;
import org.colgram.core.ColgramStorageSandbox;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ColgramNativeColemailerBridge;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;

public class ColgramSettingsActivity extends BaseFragment {

    private static final String CLOUDFLARE_WARP_PACKAGE = "com.cloudflare.onedotonedotonedotone";
    /** Request code for the system VPN consent dialog started by prepareAndStartWarp(). */
    private static final int REQ_WARP_VPN = 9181;
    /** Android's consent for the subscription tunnel, which routes the whole phone. */
    private static final int REQ_SUBSCRIPTION_VPN = 9183;
    private static final int REQ_SYSTEM_DPI_VPN = 9184;
    private static final int ID_ACTION_GUIDES = 101;

    // CG35 Multi-Category Settings Hub & Dedicated Sub-Screens
    public static final int CATEGORY_HUB = 0;
    public static final int CATEGORY_NETWORK = 1;
    public static final int CATEGORY_PRIVACY = 2;
    public static final int CATEGORY_CHATS = 3;
    public static final int CATEGORY_NEWS = 4;
    public static final int CATEGORY_APPEARANCE = 5;
    public static final int CATEGORY_TOOLS = 6;
    public static final int CATEGORY_BROADCAST = 7;
    public static final int CATEGORY_GUIDES = 8;
    public static final int CATEGORY_ABOUT = 9;

    private final int category;

    public ColgramSettingsActivity() {
        this(CATEGORY_HUB);
    }

    private ColgramSettingsActivity(int category) {
        super();
        this.category = (category >= CATEGORY_HUB && category <= CATEGORY_ABOUT) ? category : CATEGORY_HUB;
    }

    public static ColgramSettingsActivity forCategory(int category) {
        return new ColgramSettingsActivity(category);
    }

    public int getCategory() {
        return category;
    }

    private RecyclerListView listView;
    private ListAdapter listAdapter;

    private int rowCount;
    private int heroBannerRow;
    private int liveTelemetryRow;
    private int kolitiTipRow;
    private int hubCategoriesHeaderRow;
    private int catNetworkRow;
    private int catPrivacyRow;
    private int catChatsRow;
    private int catNewsRow;
    private int catAppearanceRow;
    private int catToolsRow;
    private int catBroadcastRow;
    private int catGuidesRow;
    private int catAboutRow;
    private int downloadKolitiRow;
    private int categoryGuideRow;
    private int guidesHubRow;
    private int premiumRow;
    private int localProfileRow;
    private int fakeChatToggleRow;
    private int fakeChatListRow;
    private int fakeChatStealthRow;
    private int fakeChatSoundsRow;
    private int fakeChatWallpaperRow;
    private int specialSectionRow;
    private int chatUiHeaderRow;
    private int adBlockRow;
    private int bypassNoForwardsRow;
    private int designStudioRow;
    private int selectionCircleModeRow;
    private int cleanTelegramPresetRow;
    private int downloadSpeedBoostRow;
    private int trafficSaverModeRow;
    private int trafficSaverAntiDeleteRow;
    private int infiniteStorageTrimNowRow;
    private int cloudVaultRow;
    private int chatUiSectionRow;
    private int newsHeaderRow;
    private int newsOpenFeedRow;
    private int newsTabToggleRow;
    private int newsDefaultTabRow;
    private int newsCompactModeRow;
    private int newsAutoTranslateRow;
    private int newsChannelStripRow;
    private int newsRefreshCacheRow;
    private int newsHiddenChannelsRow;
    private int newsClearBookmarksRow;
    private int newsSectionRow;
    private int appearanceHeaderRow;
    private int appearanceSectionRow;
    private int broadcastHeaderRow;
    private int broadcastSectionRow;
    private int guidesHeaderRow;
    private int guidesListStartRow;
    private int guidesListEndRow;
    private int guidesResetRow;
    private int guidesSectionRow;
    private int aboutHeaderRow;
    private int aboutVersionRow;
    private int aboutChangelogRow;
    private int aboutDiagnosticsRow;
    private int aboutSectionRow;
    private int privacyAdvancedToggleRow;
    private int networkAdvancedToggleRow;
    private int storageAdvancedToggleRow;
    private int toolsAdvancedToggleRow;
    private boolean privacyAdvancedExpanded;
    private boolean networkAdvancedExpanded;
    private boolean storageAdvancedExpanded;
    private boolean toolsAdvancedExpanded;
    private int cloakEnabledRow;
    private int cloakModelRow;
    private int sessionHygieneRow;

    private int vaultHeaderRow;
    private int antiDeleteRow;
    private int antiDeleteSelfRow;
    private int antiDeleteHighlightRow;
    private int antiDeleteWipeRow;
    private int preserveMediaRow;
    private int antiDeleteMaxMediaRow;
    private int antiDeleteGroupsChannelsMediaRow;
    private int autoPinNeverExpireRow;
    private int editHistoryRow;
    private int autoHidePhoneRow;
    private int saveOneTimeMediaRow;
    private int hideScreenshotNotifyRow;
    private int forwardNoQuoteRow;
    private int showMessageSecondsRow;
    private int showMessageIdRow;
    private int vaultSectionRow;

    private int quickBarRow;
    private int bottomBarRow;
    private int colgramNotificationsRow;
    private int antiReactionsRow;
    private int maxAnonymityRow;
    private int ghostReadRow;
    private int ghostAutoFlushRow;
    private int ghostTypingRow;
    private int ghostOnlineRow;
    private int alwaysOnlineRow;
    private int observedLastSeenRow = -1;
    private int presenceWatchlistRow = -1;
    private int stealthStoriesRow;
    private int hidePhoneLocalRow;
    private int contactSyncOptInRow;
    private int bypassFlagSecureRow;
    private int confirmCallsRow;
    private int confirmStickersRow;
    private int confirmLinksRow;
    private int cloudflareWarpRow;
    private int subscriptionRow;

    private static final ColgramOperationGate warpOperationsGate = org.colgram.core.ColgramRouteControl.WARP_GATE;
    private static final java.util.concurrent.ExecutorService warpOperations =
            org.colgram.core.ColgramRouteControl.OPERATIONS;
    private final android.os.Handler uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final ColgramSubscriptionControls subscription =
            new ColgramSubscriptionControls(this, REQ_SUBSCRIPTION_VPN, this::refreshSettings);
    private long waitingWarpConsent = -1L;
    private long warpRouteEpoch = -1L;
    private long lastWarpTapElapsedMs;
    private boolean waitingSystemDpiConsent;
    private boolean warpExternalVpnConfirmed;
    private volatile boolean allowExternalVpnReplaceForWarp;
    private boolean systemDpiExternalVpnConfirmed;
    private boolean systemDpiPending;
    private boolean screenVisible;
    private boolean destroyed;
    private boolean pendingNotifyAll;
    private boolean pendingNotifyScheduled;
    private final java.util.HashSet<Integer> pendingNotifyRows = new java.util.HashSet<>();
    private long lastNavTapMs;
    private static final String NET_STATE_DELIM = "\u0001";

    private boolean isListBusy() {
        return listView != null
                && (listView.isComputingLayout() || listView.getScrollState() != RecyclerView.SCROLL_STATE_IDLE);
    }

    private final Runnable flushPendingNotifications = new Runnable() {
        @Override
        public void run() {
            pendingNotifyScheduled = false;
            if (destroyed || isFinishing() || listAdapter == null) {
                pendingNotifyAll = false;
                pendingNotifyRows.clear();
                return;
            }
            if (isListBusy()) {
                if (listView.isComputingLayout()) {
                    schedulePendingNotifications();
                }
                return;
            }
            if (pendingNotifyAll) {
                pendingNotifyAll = false;
                pendingNotifyRows.clear();
                listAdapter.notifyDataSetChanged();
            } else if (!pendingNotifyRows.isEmpty()) {
                int[] rows = new int[pendingNotifyRows.size()];
                int idx = 0;
                for (Integer r : pendingNotifyRows) {
                    rows[idx++] = r;
                }
                pendingNotifyRows.clear();
                for (int r : rows) {
                    if (r >= 0 && r < rowCount) {
                        listAdapter.notifyItemChanged(r);
                    }
                }
            }
        }
    };

    private void schedulePendingNotifications() {
        if (destroyed || isFinishing() || pendingNotifyScheduled || listView == null) return;
        pendingNotifyScheduled = true;
        listView.post(flushPendingNotifications);
    }

    private void safeNotifyDataSetChanged() {
        if (destroyed || isFinishing() || listAdapter == null) return;
        if (isListBusy()) {
            pendingNotifyAll = true;
            pendingNotifyRows.clear();
            if (listView.isComputingLayout()) {
                schedulePendingNotifications();
            }
            return;
        }
        pendingNotifyAll = false;
        pendingNotifyRows.clear();
        listAdapter.notifyDataSetChanged();
    }

    private void safeNotifyItemChanged(int position) {
        if (destroyed || isFinishing() || listAdapter == null || position < 0 || position >= rowCount) return;
        if (isListBusy()) {
            if (!pendingNotifyAll) {
                pendingNotifyRows.add(position);
            }
            if (listView.isComputingLayout()) {
                schedulePendingNotifications();
            }
            return;
        }
        listAdapter.notifyItemChanged(position);
    }

    private void safeNotifyItemRangeChanged(int positionStart, int itemCount) {
        if (destroyed || isFinishing() || listAdapter == null || itemCount <= 0) return;
        if (isListBusy()) {
            pendingNotifyAll = true;
            pendingNotifyRows.clear();
            if (listView.isComputingLayout()) {
                schedulePendingNotifications();
            }
            return;
        }
        listAdapter.notifyItemRangeChanged(positionStart, itemCount);
    }

    private final Runnable proxyCheckRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (!destroyed && !isFinishing() && listAdapter != null) {
                if (proxyStatusRow >= 0) safeNotifyItemChanged(proxyStatusRow);
                if (currentProxyRow >= 0) safeNotifyItemChanged(currentProxyRow);
                if (publicProxyRow >= 0) safeNotifyItemChanged(publicProxyRow);
            }
        }
    };
    private String lastVisibleNetworkState = "";
    private String lastHeroStateKey = "";

    private final java.util.concurrent.atomic.AtomicBoolean warpVerifyInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private void verifyWarpLiveStateAsync(Context ctx) {
        if (ctx == null || !warpVerifyInFlight.compareAndSet(false, true)) return;
        final Context appCtx = ctx.getApplicationContext();
        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
            try {
                org.colgram.core.ColgramWarpTunnel.verifyLiveState(appCtx);
            } catch (Throwable ignored) {
            } finally {
                warpVerifyInFlight.set(false);
            }
        });
    }

    private boolean netStateSnapActive;
    private String netStateSnapSysStatus;
    private boolean netStateSnapSysActiveOrStopping;

    private String buildVisibleNetworkState() {
        Context ctx = getContext();
        verifyWarpLiveStateAsync(ctx);
        boolean sysOrStopping = ctx != null && org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(ctx);
        String sysStatus = ctx == null ? "unavailable" : org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(ctx);
        netStateSnapSysActiveOrStopping = sysOrStopping;
        netStateSnapSysStatus = sysStatus;
        netStateSnapActive = true;
        try {
            return warpStatusLine() + NET_STATE_DELIM + ColgramProxyDoctor.getStatusSummary()
                    + NET_STATE_DELIM + ColgramConfig.isWarpEnabled() + NET_STATE_DELIM + warpOperationsGate.isPending()
                    + NET_STATE_DELIM + org.colgram.core.ColgramWarpTunnel.isUp()
                    + NET_STATE_DELIM + org.colgram.core.ColgramWarpTunnel.isReconnecting()
                    + NET_STATE_DELIM + dpiStatusLine()
                    + NET_STATE_DELIM + systemDpiStatusLine() + NET_STATE_DELIM + systemDpiPending + NET_STATE_DELIM + sysOrStopping
                    + NET_STATE_DELIM + ColgramProxyManager.hasActiveRouteForUi()
                    + NET_STATE_DELIM + ColgramProxyManager.getProxySelectionStatus() + NET_STATE_DELIM + subscriptionStatusLine()
                    + NET_STATE_DELIM + isAndroidVpnActive();
        } finally {
            netStateSnapActive = false;
            netStateSnapSysStatus = null;
        }
    }

    private static final long NETWORK_STATE_POLL_INTERVAL_MS = 5000L;
    private static final long NETWORK_STATE_POLL_THROTTLED_MS = 10000L;

    private final Runnable refreshVisibleNetworkState = new Runnable() {
        @Override
        public void run() {
            if (!screenVisible) return;
            if (org.telegram.messenger.ApplicationLoader.mainInterfacePaused) {
                return;
            }
            Context pollCtx = getParentActivity();
            boolean richAllowed = pollCtx == null || org.colgram.core.ColgramOptimizer.snapshotMotionState(pollCtx);
            boolean pendingNetOp = warpOperationsGate.isPending()
                    || org.colgram.core.ColgramWarpTunnel.isReconnecting();
            // CG68: Gate 5s network status poll to HUB / NETWORK screens or active WARP transitions.
            if (category != CATEGORY_HUB && category != CATEGORY_NETWORK && !pendingNetOp) {
                return;
            }
            if (!richAllowed && category != CATEGORY_NETWORK && !pendingNetOp) {
                return;
            }
            String state = buildVisibleNetworkState();
            if (!state.equals(lastVisibleNetworkState)) {
                String[] prevParts = lastVisibleNetworkState.split(NET_STATE_DELIM, -1);
                String[] nextParts = state.split(NET_STATE_DELIM, -1);
                lastVisibleNetworkState = state;
                if (listAdapter != null && pollCtx != null) {
                    boolean heroChanged = !state.equals(lastHeroStateKey);
                    if (prevParts.length == nextParts.length && nextParts.length >= 14) {
                        boolean warpChanged = !prevParts[0].equals(nextParts[0]) || !prevParts[2].equals(nextParts[2])
                                || !prevParts[3].equals(nextParts[3]) || !prevParts[4].equals(nextParts[4])
                                || !prevParts[5].equals(nextParts[5]) || !prevParts[13].equals(nextParts[13]);
                        boolean dpiChanged = !prevParts[6].equals(nextParts[6]);
                        boolean sysDpiChanged = !prevParts[7].equals(nextParts[7]) || !prevParts[8].equals(nextParts[8])
                                || !prevParts[9].equals(nextParts[9]);
                        boolean proxyChanged = !prevParts[1].equals(nextParts[1]) || !prevParts[10].equals(nextParts[10])
                                || !prevParts[11].equals(nextParts[11]);
                        boolean subChanged = !prevParts[12].equals(nextParts[12]);
                        heroChanged = warpChanged || dpiChanged || sysDpiChanged || proxyChanged;
                        if (heroChanged && heroBannerRow >= 0 && heroBannerRow < rowCount) {
                            lastHeroStateKey = state;
                            safeNotifyItemChanged(heroBannerRow);
                        }
                        if (heroChanged && catNetworkRow >= 0 && catNetworkRow < rowCount) safeNotifyItemChanged(catNetworkRow);
                        if ((proxyChanged || dpiChanged || warpChanged || subChanged) && directConnectionRow >= 0 && directConnectionRow < rowCount) safeNotifyItemChanged(directConnectionRow);
                        if (proxyChanged && publicProxyRow >= 0 && publicProxyRow < rowCount) safeNotifyItemChanged(publicProxyRow);
                        if (warpChanged && cloudflareWarpRow >= 0 && cloudflareWarpRow < rowCount) safeNotifyItemChanged(cloudflareWarpRow);
                        if (subChanged && subscriptionRow >= 0 && subscriptionRow < rowCount) safeNotifyItemChanged(subscriptionRow);
                        if (subChanged && subscriptionNodeRow >= 0 && subscriptionNodeRow < rowCount) safeNotifyItemChanged(subscriptionNodeRow);
                        if (proxyChanged && currentProxyRow >= 0 && currentProxyRow < rowCount) safeNotifyItemChanged(currentProxyRow);
                        if (proxyChanged && proxyStatusRow >= 0 && proxyStatusRow < rowCount) safeNotifyItemChanged(proxyStatusRow);
                        if (dpiChanged && dpiBypassRow >= 0 && dpiBypassRow < rowCount) safeNotifyItemChanged(dpiBypassRow);
                        if (sysDpiChanged && systemDpiRow >= 0 && systemDpiRow < rowCount) safeNotifyItemChanged(systemDpiRow);
                        if ((proxyChanged || warpChanged) && callsRow >= 0 && callsRow < rowCount) safeNotifyItemChanged(callsRow);
                        if ((proxyChanged || warpChanged) && browserRow >= 0 && browserRow < rowCount) safeNotifyItemChanged(browserRow);
                    } else {
                        lastHeroStateKey = state;
                        int[] rowsToUpdate = {
                                heroBannerRow, catNetworkRow, directConnectionRow, publicProxyRow, cloudflareWarpRow,
                                subscriptionRow, subscriptionNodeRow, currentProxyRow,
                                proxyStatusRow, dpiBypassRow, systemDpiRow, callsRow, browserRow
                        };
                        for (int r : rowsToUpdate) {
                            if (r >= 0 && r < rowCount) {
                                safeNotifyItemChanged(r);
                            }
                        }
                    }
                }
            }
            if (listView != null) {
                for (int c = 0; c < listView.getChildCount(); c++) {
                    View ch = listView.getChildAt(c);
                    if (ch instanceof ColgramUiKit.LiveTelemetryCardView) {
                        ((ColgramUiKit.LiveTelemetryCardView) ch).refreshTelemetry();
                    }
                }
            }
            if (richAllowed || category == CATEGORY_NETWORK || pendingNetOp) {
                uiHandler.postDelayed(this, richAllowed ? NETWORK_STATE_POLL_INTERVAL_MS : NETWORK_STATE_POLL_THROTTLED_MS);
            }
        }
    };

    private int networkHeaderRow;
    private int directConnectionRow;
    private int publicProxyRow;
    private int subscriptionNodeRow;
    private int callsRow;
    private int browserRow;
    private int resourceHeaderRow;
    private int dataSettingsRow;
    private int cacheSettingsRow;
    private int filesHubRow;
    private int infiniteStorageRow;
    private int storageCapRow;
    private int lazyShadowVaultRow;
    private int malwareShieldRow;
    private int resourceSectionRow;
    private int dpiBypassRow;
    private int systemDpiRow;
    private int dohRow;
    private int builtinProxyRow;
    private int proxyBrowserRow;
    private int currentProxyRow;
    private int ownProxyRow;
    private int proxyStatusRow;
    private int relayUrlRow;
    private int autoProxyRow;
    private int ipv6BypassRow;
    private int dcRemapRow;
    private int excludeStockTgFromVpnRow;
    private int filterOtherTgAppsRow;
    private int networkSectionRow;

    private int sandboxHeaderRow;
    private int sandboxStorageRow;
    private int accountVaultRow;
    private int accountExportImportRow;
    private int liveWallpaperRow;
    private int menuEffectsRow;
    private int alwaysBackgroundRow;
    private int pinnedBgNotificationRow;
    private int batteryAutostartRow;
    private int batteryExemptionStatusRow;
    private int settingsBackupRow;
    private int sandboxSectionRow;

    private int botsHeaderRow;
    private int defenderRow;
    private int botRealtimeRow;
    private int botTestRow;
    private int postButtonsRow;
    private String lastBotTestReport;
    private int pluginsRow;
    private int antiSpamRow;
    private int colemailerBroadcastRow;
    private int colemailerCommandsRow;
    private int spamGuardMasterRow;
    private int antiPingBigGroupsRow;
    private int collapseSpamPingsRow;
    private int autoClearMentionsRow;
    private int autoReplyRow;
    private int tempMailRow;
    private int versionsRow;
    private int botsSectionRow;

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        ColgramConfig.init(getParentActivity());
        ColgramShieldConfig.init(getParentActivity());
        ColgramPremiumConfig.init(getParentActivity());
        org.colgram.core.ColgramLocalProfileStore.init(getParentActivity());
        org.colgram.core.ColgramNotificationPrefs.init(getParentActivity());
        org.colgram.core.ColgramAntiReactionsStore.init(getParentActivity());
        org.colgram.core.ColgramDesignConfig.init(getParentActivity());
        org.colgram.core.ColgramTrafficSaver.init(getParentActivity());
        org.colgram.core.ColgramCloudVault.init(getParentActivity());
        updateRows();
        return true;
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_WARP_VPN) {
            if (!warpRequested(waitingWarpConsent)) return;
            if (resultCode == android.app.Activity.RESULT_OK) {
                startWarpTunnel();
            } else {
                Context context = getContext();
                if (context != null) cancelWarp(context);
                refreshSettings();
            }
            return;
        }
        if (requestCode == REQ_SYSTEM_DPI_VPN) {
            if (!waitingSystemDpiConsent) return;
            waitingSystemDpiConsent = false;
            Context context = getContext();
            if (resultCode == android.app.Activity.RESULT_OK && context != null) {
                startSystemDpiFromSettings(context.getApplicationContext());
            } else {
                systemDpiPending = false;
                refreshSettings();
            }
            return;
        }
        if (subscription.onActivityResult(requestCode, resultCode)) return;
        super.onActivityResultFragment(requestCode, resultCode, data);
    }

    private void resetAllRowIndices() {
        heroBannerRow = -1;
        liveTelemetryRow = -1;
        kolitiTipRow = -1;
        hubCategoriesHeaderRow = -1;
        catNetworkRow = -1;
        catPrivacyRow = -1;
        catChatsRow = -1;
        catNewsRow = -1;
        catAppearanceRow = -1;
        catToolsRow = -1;
        catBroadcastRow = -1;
        catGuidesRow = -1;
        catAboutRow = -1;
        downloadKolitiRow = -1;
        categoryGuideRow = -1;
        guidesHubRow = -1;
        premiumRow = -1;
        localProfileRow = -1;
        fakeChatToggleRow = -1;
        fakeChatListRow = -1;
        fakeChatStealthRow = -1;
        fakeChatSoundsRow = -1;
        fakeChatWallpaperRow = -1;
        specialSectionRow = -1;
        chatUiHeaderRow = -1;
        adBlockRow = -1;
        bypassNoForwardsRow = -1;
        designStudioRow = -1;
        selectionCircleModeRow = -1;
        cleanTelegramPresetRow = -1;
        downloadSpeedBoostRow = -1;
        trafficSaverModeRow = -1;
        trafficSaverAntiDeleteRow = -1;
        infiniteStorageTrimNowRow = -1;
        cloudVaultRow = -1;
        chatUiSectionRow = -1;
        newsHeaderRow = -1;
        newsOpenFeedRow = -1;
        newsTabToggleRow = -1;
        newsDefaultTabRow = -1;
        newsCompactModeRow = -1;
        newsAutoTranslateRow = -1;
        newsChannelStripRow = -1;
        newsRefreshCacheRow = -1;
        newsHiddenChannelsRow = -1;
        newsClearBookmarksRow = -1;
        newsSectionRow = -1;
        appearanceHeaderRow = -1;
        appearanceSectionRow = -1;
        broadcastHeaderRow = -1;
        broadcastSectionRow = -1;
        guidesHeaderRow = -1;
        guidesListStartRow = -1;
        guidesListEndRow = -1;
        guidesResetRow = -1;
        guidesSectionRow = -1;
        aboutHeaderRow = -1;
        aboutVersionRow = -1;
        aboutChangelogRow = -1;
        aboutDiagnosticsRow = -1;
        aboutSectionRow = -1;
        privacyAdvancedToggleRow = -1;
        networkAdvancedToggleRow = -1;
        storageAdvancedToggleRow = -1;
        toolsAdvancedToggleRow = -1;
        cloakEnabledRow = -1;
        cloakModelRow = -1;
        sessionHygieneRow = -1;
        vaultHeaderRow = -1;
        antiDeleteRow = -1;
        antiDeleteSelfRow = -1;
        antiDeleteHighlightRow = -1;
        antiDeleteWipeRow = -1;
        preserveMediaRow = -1;
        antiDeleteMaxMediaRow = -1;
        antiDeleteGroupsChannelsMediaRow = -1;
        autoPinNeverExpireRow = -1;
        editHistoryRow = -1;
        autoHidePhoneRow = -1;
        saveOneTimeMediaRow = -1;
        hideScreenshotNotifyRow = -1;
        forwardNoQuoteRow = -1;
        showMessageSecondsRow = -1;
        showMessageIdRow = -1;
        vaultSectionRow = -1;
        quickBarRow = -1;
        bottomBarRow = -1;
        colgramNotificationsRow = -1;
        antiReactionsRow = -1;
        maxAnonymityRow = -1;
        ghostReadRow = -1;
        ghostAutoFlushRow = -1;
        ghostTypingRow = -1;
        ghostOnlineRow = -1;
        alwaysOnlineRow = -1;
        observedLastSeenRow = -1;
        presenceWatchlistRow = -1;
        stealthStoriesRow = -1;
        hidePhoneLocalRow = -1;
        contactSyncOptInRow = -1;
        bypassFlagSecureRow = -1;
        confirmCallsRow = -1;
        confirmStickersRow = -1;
        confirmLinksRow = -1;
        cloudflareWarpRow = -1;
        subscriptionRow = -1;
        networkHeaderRow = -1;
        directConnectionRow = -1;
        publicProxyRow = -1;
        subscriptionNodeRow = -1;
        callsRow = -1;
        browserRow = -1;
        resourceHeaderRow = -1;
        dataSettingsRow = -1;
        cacheSettingsRow = -1;
        filesHubRow = -1;
        infiniteStorageRow = -1;
        storageCapRow = -1;
        lazyShadowVaultRow = -1;
        malwareShieldRow = -1;
        resourceSectionRow = -1;
        dpiBypassRow = -1;
        systemDpiRow = -1;
        dohRow = -1;
        builtinProxyRow = -1;
        proxyBrowserRow = -1;
        currentProxyRow = -1;
        ownProxyRow = -1;
        proxyStatusRow = -1;
        relayUrlRow = -1;
        autoProxyRow = -1;
        ipv6BypassRow = -1;
        dcRemapRow = -1;
        excludeStockTgFromVpnRow = -1;
        filterOtherTgAppsRow = -1;
        networkSectionRow = -1;
        sandboxHeaderRow = -1;
        sandboxStorageRow = -1;
        accountVaultRow = -1;
        accountExportImportRow = -1;
        liveWallpaperRow = -1;
        menuEffectsRow = -1;
        alwaysBackgroundRow = -1;
        pinnedBgNotificationRow = -1;
        batteryAutostartRow = -1;
        batteryExemptionStatusRow = -1;
        settingsBackupRow = -1;
        sandboxSectionRow = -1;
        botsHeaderRow = -1;
        defenderRow = -1;
        botRealtimeRow = -1;
        botTestRow = -1;
        postButtonsRow = -1;
        pluginsRow = -1;
        antiSpamRow = -1;
        colemailerBroadcastRow = -1;
        colemailerCommandsRow = -1;
        spamGuardMasterRow = -1;
        antiPingBigGroupsRow = -1;
        collapseSpamPingsRow = -1;
        autoClearMentionsRow = -1;
        autoReplyRow = -1;
        tempMailRow = -1;
        versionsRow = -1;
        botsSectionRow = -1;
    }

    private void updateRows() {
        rowCount = 0;
        resetAllRowIndices();

        if (category == CATEGORY_HUB) {
            heroBannerRow = rowCount++;
            liveTelemetryRow = rowCount++;
        }
        if (category != CATEGORY_GUIDES) {
            kolitiTipRow = rowCount++;
        }

        if (category == CATEGORY_HUB) {
            // Breathable Telegram-native 9-Category Settings Hub (zero duplicates!)
            hubCategoriesHeaderRow = rowCount++;
            catNetworkRow = rowCount++;
            catPrivacyRow = rowCount++;
            catChatsRow = rowCount++;
            catNewsRow = rowCount++;
            catAppearanceRow = rowCount++;
            catToolsRow = rowCount++;
            catBroadcastRow = rowCount++;
            catGuidesRow = rowCount++;
            catAboutRow = rowCount++;
            if (!ColgramBuildFlags.KOLITI_ENABLED) {
                downloadKolitiRow = rowCount++;
            }
            if (getContext() != null && !org.colgram.core.ColgramPowerGuard.isBatteryExemptionGranted(getContext())) {
                batteryExemptionStatusRow = rowCount++;
            }
            specialSectionRow = rowCount++;
        } else if (category == CATEGORY_NETWORK) {
            // 1. Обход и сеть
            networkHeaderRow = rowCount++;
            categoryGuideRow = rowCount++;
            dpiBypassRow = rowCount++;
            systemDpiRow = rowCount++;
            downloadSpeedBoostRow = rowCount++;
            trafficSaverModeRow = rowCount++;
            trafficSaverAntiDeleteRow = rowCount++;
            autoProxyRow = rowCount++;
            ownProxyRow = rowCount++;
            networkAdvancedToggleRow = rowCount++;
            if (networkAdvancedExpanded) {
                directConnectionRow = rowCount++;
                publicProxyRow = rowCount++;
                cloudflareWarpRow = rowCount++;
                subscriptionRow = rowCount++;
                subscriptionNodeRow = rowCount++;
                callsRow = rowCount++;
                browserRow = rowCount++;
                dohRow = rowCount++;
                builtinProxyRow = rowCount++;
                proxyBrowserRow = rowCount++;
                currentProxyRow = rowCount++;
                proxyStatusRow = rowCount++;
                relayUrlRow = rowCount++;
                ipv6BypassRow = rowCount++;
                dcRemapRow = rowCount++;
                excludeStockTgFromVpnRow = rowCount++;
            }
            networkSectionRow = rowCount++;
        } else if (category == CATEGORY_PRIVACY) {
            // 2. Приватность и антиудаление
            vaultHeaderRow = rowCount++;
            categoryGuideRow = rowCount++;
            maxAnonymityRow = rowCount++;
            ghostReadRow = rowCount++;
            ghostAutoFlushRow = rowCount++;
            ghostTypingRow = rowCount++;
            ghostOnlineRow = rowCount++;
            alwaysOnlineRow = rowCount++;
            observedLastSeenRow = rowCount++;
            presenceWatchlistRow = rowCount++;
            stealthStoriesRow = rowCount++;
            antiDeleteRow = rowCount++;
            antiDeleteSelfRow = rowCount++;
            preserveMediaRow = rowCount++;
            antiDeleteMaxMediaRow = rowCount++;
            antiDeleteGroupsChannelsMediaRow = rowCount++;
            autoPinNeverExpireRow = rowCount++;
            editHistoryRow = rowCount++;
            antiDeleteHighlightRow = rowCount++;
            antiDeleteWipeRow = rowCount++;
            cloakEnabledRow = rowCount++;
            cloakModelRow = rowCount++;
            sessionHygieneRow = rowCount++;
            privacyAdvancedToggleRow = rowCount++;
            if (privacyAdvancedExpanded) {
                autoHidePhoneRow = rowCount++;
                hidePhoneLocalRow = rowCount++;
                contactSyncOptInRow = rowCount++;
                saveOneTimeMediaRow = rowCount++;
                hideScreenshotNotifyRow = rowCount++;
                bypassFlagSecureRow = rowCount++;
                confirmCallsRow = rowCount++;
                confirmStickersRow = rowCount++;
                confirmLinksRow = rowCount++;
            }
            vaultSectionRow = rowCount++;
        } else if (category == CATEGORY_CHATS) {
            // 3. Чаты и сообщения
            chatUiHeaderRow = rowCount++;
            categoryGuideRow = rowCount++;
            adBlockRow = rowCount++;
            spamGuardMasterRow = rowCount++;
            antiPingBigGroupsRow = rowCount++;
            collapseSpamPingsRow = rowCount++;
            autoClearMentionsRow = rowCount++;
            antiReactionsRow = rowCount++;
            antiSpamRow = rowCount++;
            colgramNotificationsRow = rowCount++;
            filterOtherTgAppsRow = rowCount++;
            quickBarRow = rowCount++;
            bypassNoForwardsRow = rowCount++;
            forwardNoQuoteRow = rowCount++;
            showMessageSecondsRow = rowCount++;
            showMessageIdRow = rowCount++;
            chatUiSectionRow = rowCount++;
        } else if (category == CATEGORY_NEWS) {
            // 4. Новости и лента (Telegram Premium-style feed)
            newsHeaderRow = rowCount++;
            categoryGuideRow = rowCount++;
            newsOpenFeedRow = rowCount++;
            newsTabToggleRow = rowCount++;
            newsDefaultTabRow = rowCount++;
            newsCompactModeRow = rowCount++;
            newsAutoTranslateRow = rowCount++;
            newsChannelStripRow = rowCount++;
            newsRefreshCacheRow = rowCount++;
            newsHiddenChannelsRow = rowCount++;
            newsClearBookmarksRow = rowCount++;
            newsSectionRow = rowCount++;
        } else if (category == CATEGORY_APPEARANCE) {
            // 5. Интерфейс и внешний вид
            appearanceHeaderRow = rowCount++;
            categoryGuideRow = rowCount++;
            designStudioRow = rowCount++;
            selectionCircleModeRow = rowCount++;
            bottomBarRow = rowCount++;
            menuEffectsRow = rowCount++;
            cleanTelegramPresetRow = rowCount++;
            liveWallpaperRow = rowCount++;
            localProfileRow = rowCount++;
            premiumRow = rowCount++;
            appearanceSectionRow = rowCount++;
        } else if (category == CATEGORY_TOOLS) {
            // 6. Фейк-чаты, хранилище, батарея и инструменты
            resourceHeaderRow = rowCount++;
            categoryGuideRow = rowCount++;
            fakeChatListRow = rowCount++;
            fakeChatToggleRow = rowCount++;
            fakeChatStealthRow = rowCount++;
            fakeChatSoundsRow = rowCount++;
            fakeChatWallpaperRow = rowCount++;
            filesHubRow = rowCount++;
            storageCapRow = rowCount++;
            infiniteStorageRow = rowCount++;
            infiniteStorageTrimNowRow = rowCount++;
            cloudVaultRow = rowCount++;
            dataSettingsRow = rowCount++;
            cacheSettingsRow = rowCount++;
            alwaysBackgroundRow = rowCount++;
            pinnedBgNotificationRow = rowCount++;
            batteryAutostartRow = rowCount++;
            storageAdvancedToggleRow = rowCount++;
            if (storageAdvancedExpanded) {
                lazyShadowVaultRow = rowCount++;
                sandboxStorageRow = rowCount++;
                malwareShieldRow = rowCount++;
            }
            resourceSectionRow = rowCount++;

            sandboxHeaderRow = rowCount++;
            accountVaultRow = rowCount++;
            accountExportImportRow = rowCount++;
            settingsBackupRow = rowCount++;
            sandboxSectionRow = rowCount++;

            botsHeaderRow = rowCount++;
            pluginsRow = rowCount++;
            defenderRow = rowCount++;
            postButtonsRow = rowCount++;
            tempMailRow = rowCount++;
            toolsAdvancedToggleRow = rowCount++;
            if (toolsAdvancedExpanded) {
                botRealtimeRow = rowCount++;
                botTestRow = rowCount++;
            }
            botsSectionRow = rowCount++;
        } else if (category == CATEGORY_BROADCAST) {
            // 7. Рассылка и автоматизация
            broadcastHeaderRow = rowCount++;
            categoryGuideRow = rowCount++;
            colemailerBroadcastRow = rowCount++;
            colemailerCommandsRow = rowCount++;
            autoReplyRow = rowCount++;
            broadcastSectionRow = rowCount++;
        } else if (category == CATEGORY_GUIDES) {
            // 8. Гайды и обучение
            guidesHeaderRow = rowCount++;
            guidesHubRow = rowCount++;
            guidesListStartRow = rowCount;
            rowCount += ColgramGuideSheet.getAllGuides().size();
            guidesListEndRow = rowCount;
            guidesResetRow = rowCount++;
            guidesSectionRow = rowCount++;
        } else if (category == CATEGORY_ABOUT) {
            // 9. О Colgram
            aboutHeaderRow = rowCount++;
            aboutVersionRow = rowCount++;
            aboutChangelogRow = rowCount++;
            versionsRow = rowCount++;
            aboutDiagnosticsRow = rowCount++;
            aboutSectionRow = rowCount++;
        }

        safeNotifyDataSetChanged();
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(getCategoryTitle());
        ColgramMenuChrome.styleActionBar(actionBar);
        org.telegram.ui.ActionBar.ActionBarMenu actionMenu = actionBar.createMenu();
        org.telegram.ui.ActionBar.ActionBarMenuItem guideMenuItem = actionMenu.addItem(ID_ACTION_GUIDES, R.drawable.msg_info);
        guideMenuItem.setContentDescription("Видео-гайды и обучение");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == ID_ACTION_GUIDES) {
                    String catGuide = getCategoryGuideId();
                    if (catGuide != null) {
                        ColgramGuideSheet.showGuide(ColgramSettingsActivity.this, catGuide);
                    } else {
                        ColgramGuideSheet.showAllGuidesHub(getParentActivity(), ColgramSettingsActivity.this);
                    }
                }
            }
        });

        fragmentView = new FrameLayout(context);
        FrameLayout frameLayout = (FrameLayout) fragmentView;
        frameLayout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        ColgramMenuChrome.setupTelegramSectionsList(listView);
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE
                        && (pendingNotifyAll || !pendingNotifyRows.isEmpty())) {
                    schedulePendingNotifications();
                }
            }
        });
        frameLayout.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listAdapter = new ListAdapter(context);
        listView.setAdapter(listAdapter);
        // One-shot ColgramMenuChrome.Motion.playSectionIconPop(listView) is already scheduled by setupTelegramSectionsList(listView).

        listView.setOnItemClickListener((view, position) -> {
            if (isFinishing()) return;
            if (position == defenderRow || position == antiSpamRow || position == colemailerBroadcastRow || position == autoReplyRow
                    || position == tempMailRow || position == versionsRow
                    || position == dataSettingsRow || position == cacheSettingsRow
                    || position == ownProxyRow
                    || position == pluginsRow || position == accountVaultRow || position == accountExportImportRow
                    || position == premiumRow || position == localProfileRow || position == fakeChatListRow
                    || position == filesHubRow || position == colgramNotificationsRow
                    || position == guidesHubRow || position == designStudioRow
                    || position == catNetworkRow || position == catPrivacyRow || position == catChatsRow
                    || position == catNewsRow || position == catAppearanceRow || position == catToolsRow
                    || position == catBroadcastRow || position == catGuidesRow || position == catAboutRow
                    || position == downloadKolitiRow
                    || position == newsOpenFeedRow) {
                long now = android.os.SystemClock.uptimeMillis();
                if (now - lastNavTapMs < 360L) return;
                lastNavTapMs = now;
            }
            if (position == catNetworkRow) {
                presentFragment(forCategory(CATEGORY_NETWORK));
                return;
            } else if (position == catPrivacyRow) {
                presentFragment(forCategory(CATEGORY_PRIVACY));
                return;
            } else if (position == catChatsRow) {
                presentFragment(forCategory(CATEGORY_CHATS));
                return;
            } else if (position == catNewsRow) {
                presentFragment(forCategory(CATEGORY_NEWS));
                return;
            } else if (position == catAppearanceRow) {
                presentFragment(forCategory(CATEGORY_APPEARANCE));
                return;
            } else if (position == catToolsRow) {
                presentFragment(forCategory(CATEGORY_TOOLS));
                return;
            } else if (position == catBroadcastRow) {
                presentFragment(forCategory(CATEGORY_BROADCAST));
                return;
            } else if (position == catGuidesRow) {
                presentFragment(forCategory(CATEGORY_GUIDES));
                return;
            } else if (position == catAboutRow) {
                presentFragment(forCategory(CATEGORY_ABOUT));
                return;
            } else if (position == downloadKolitiRow) {
                presentFragment(new ColgramVersionsActivity());
                return;
            } else if (position == categoryGuideRow) {
                String gId = getCategoryGuideId();
                if (gId != null) {
                    ColgramGuideSheet.showGuide(this, gId);
                } else {
                    ColgramGuideSheet.showAllGuidesHub(getParentActivity(), this);
                }
                return;
            } else if (guidesListStartRow >= 0 && position >= guidesListStartRow && position < guidesListEndRow) {
                java.util.List<ColgramGuideSheet.GuideSpec> all = ColgramGuideSheet.getAllGuides();
                int idx = position - guidesListStartRow;
                if (idx >= 0 && idx < all.size()) {
                    ColgramGuideSheet.showGuide(this, all.get(idx).id);
                }
                return;
            } else if (position == guidesResetRow) {
                ColgramGuideSheet.resetSeenGuides(getContext());
                safeNotifyDataSetChanged();
                ColgramUiKit.showNotice(this, R.drawable.msg_reset, "Отметки прохождения гайдов сброшены", false);
                return;
            } else if (position == newsOpenFeedRow) {
                presentFragment(new ColgramNewsFeedActivity());
                return;
            } else if (position == newsTabToggleRow) {
                boolean next = !ColgramBottomBarConfig.isNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_NEWS);
                ColgramBottomBarConfig.setNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_NEWS, next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                ColgramUiKit.showNotice(this, R.drawable.msg_channel,
                        next ? "Вкладка «Новости» показана в нижней панели" : "Вкладка «Новости» скрыта из нижней панели",
                        false);
                return;
            } else if (position == newsDefaultTabRow) {
                showNewsDefaultTabPicker();
                return;
            } else if (position == newsCompactModeRow) {
                Context ctx = getContext();
                boolean next = !org.colgram.core.ColgramNewsConfig.isCompactMode(ctx);
                org.colgram.core.ColgramNewsConfig.setCompactMode(ctx, next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                return;
            } else if (position == newsAutoTranslateRow) {
                Context ctx = getContext();
                boolean next = !org.colgram.core.ColgramNewsConfig.isAutoTranslateEnabled(ctx);
                org.colgram.core.ColgramNewsConfig.setAutoTranslateEnabled(ctx, next);
                if (next) org.colgram.core.ColgramNewsConfig.setTranslateBannerDismissed(ctx, false);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                return;
            } else if (position == newsChannelStripRow) {
                Context ctx = getContext();
                boolean next = !org.colgram.core.ColgramNewsConfig.isChannelStripVisible(ctx);
                org.colgram.core.ColgramNewsConfig.setChannelStripVisible(ctx, next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                return;
            } else if (position == newsRefreshCacheRow) {
                Context ctx = getContext();
                org.colgram.core.ColgramNewsConfig.bumpCacheEpoch();
                org.colgram.core.ColgramNewsConfig.setTranslateBannerDismissed(ctx, false);
                ColgramUiKit.showNotice(this, R.drawable.msg_retry, "Кэш ленты сброшен — свежие посты загрузятся при открытии", false);
                return;
            } else if (position == newsHiddenChannelsRow) {
                Context ctx = getContext();
                Activity act = getParentActivity();
                int hidden = org.colgram.core.ColgramNewsConfig.getHiddenChannels(ctx).size();
                if (hidden <= 0) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_info, "Скрытых каналов нет", false);
                    return;
                }
                if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                    ColgramUiKit.showConfirmSheet(
                            act, resourceProvider, R.drawable.msg_unmute,
                            "Вернуть скрытые каналы?",
                            "Будет возвращено в ленту каналов: " + hidden + ". Закладки останутся без изменений.",
                            "Вернуть", false, () -> {
                                org.colgram.core.ColgramNewsConfig.clearHiddenChannels(ctx);
                                if (newsHiddenChannelsRow >= 0) {
                                    safeNotifyItemChanged(newsHiddenChannelsRow);
                                }
                                ColgramUiKit.showNotice(this, R.drawable.msg_unmute, "Скрытые каналы возвращены в ленту", false);
                            },
                            LocaleController.getString(R.string.Cancel), null);
                }
                return;
            } else if (position == newsClearBookmarksRow) {
                Context ctx = getContext();
                Activity act = getParentActivity();
                int saved = org.colgram.core.ColgramNewsConfig.getBookmarkedKeys(ctx).size();
                if (saved <= 0) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_info, "Закладок пока нет", false);
                    return;
                }
                if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                    ColgramUiKit.showConfirmSheet(
                            act, resourceProvider, R.drawable.msg_delete,
                            "Очистить закладки ленты?",
                            "Будет удалено сохранённых закладок: " + saved + ". Скрытые каналы не затронутся.",
                            "Очистить", true, () -> {
                                org.colgram.core.ColgramNewsConfig.clearBookmarks(ctx);
                                if (newsClearBookmarksRow >= 0) {
                                    safeNotifyItemChanged(newsClearBookmarksRow);
                                }
                                ColgramUiKit.showNotice(this, R.drawable.msg_clear, "Закладки ленты очищены", false);
                            },
                            LocaleController.getString(R.string.Cancel), null);
                }
                return;
            } else if (position == adBlockRow) {
                boolean next = !ColgramPremiumConfig.isBlockSponsoredAdsEnabled();
                ColgramPremiumConfig.setBlockSponsoredAdsEnabled(next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                if (next) {
                    try {
                        getMessagesController().colgramPurgeSponsoredAds();
                        org.telegram.messenger.video.VideoAds.colgramClearCache();
                    } catch (Throwable ignored) {}
                }
                ColgramUiKit.showNotice(this, R.drawable.outline_shield_check,
                        next ? "Блокировщик рекламы и видеорекламы ВКЛ" : "Блокировщик рекламы ВЫКЛ",
                        false);
                return;
            } else if (position == bypassNoForwardsRow) {
                boolean next = !ColgramPremiumConfig.isBypassNoForwardsEnabled();
                ColgramPremiumConfig.setBypassNoForwardsEnabled(next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                return;
            } else if (position == selectionCircleModeRow) {
                showSelectionCircleModePicker();
                return;
            } else if (position == cleanTelegramPresetRow) {
                org.colgram.core.ColgramDesignConfig.applyCleanTelegramPreset();
                try {
                    Theme.ThemeInfo cur = Theme.getCurrentTheme();
                    if (cur != null) {
                        LaunchActivity.colgramSyncAllPanesAfterTheme(cur, false);
                    }
                } catch (Throwable ignored) {}
                safeNotifyDataSetChanged();
                ColgramUiKit.showNotice(this, R.drawable.settings_power,
                        "Применён лёгкий чистый интерфейс (минимум анимаций и расхода батареи)", false);
                return;
            } else if (position == downloadSpeedBoostRow) {
                Context ctx = getContext();
                if (ctx != null) org.colgram.core.ColgramDesignConfig.init(ctx);
                boolean next = !org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled();
                org.colgram.core.ColgramDesignConfig.setDownloadSpeedBoostEnabled(next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                return;
            } else if (position == trafficSaverModeRow) {
                showTrafficSaverModePicker();
                return;
            } else if (position == trafficSaverAntiDeleteRow) {
                Context ctx = getContext();
                boolean next = !org.colgram.core.ColgramTrafficSaver.isPreserveAntiDeleteMedia(ctx);
                org.colgram.core.ColgramTrafficSaver.setPreserveAntiDeleteMedia(ctx, next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                if (trafficSaverModeRow >= 0) safeNotifyItemChanged(trafficSaverModeRow);
                ColgramUiKit.showNotice(this, R.drawable.outline_shield_check,
                        next ? "Медиа для антиудаления защищены и кэшируются даже при экономии трафика"
                                : "Сохранение медиа для антиудаления при экономии трафика выключено",
                        false);
                return;
            } else if (position == infiniteStorageTrimNowRow) {
                Context ctx = getContext();
                if (ctx == null) return;
                ColgramUiKit.showNotice(this, R.drawable.msg_clearcache, "Очищаю .tmp и сжимаю локальный кэш (анти-удаление защищено)…", false);
                org.colgram.core.ColgramInfiniteStorage.purgeTempAndTrimNowAsync(ctx, (freedBytes, remainingBytes, summary) ->
                        AndroidUtilities.runOnUIThread(() -> {
                            if (destroyed || isFinishing()) return;
                            if (storageCapRow >= 0) safeNotifyItemChanged(storageCapRow);
                            if (infiniteStorageRow >= 0) safeNotifyItemChanged(infiniteStorageRow);
                            if (infiniteStorageTrimNowRow >= 0) safeNotifyItemChanged(infiniteStorageTrimNowRow);
                            ColgramUiKit.showNotice(ColgramSettingsActivity.this, R.drawable.msg_check_s,
                                    "Освобождено " + org.colgram.core.ColgramTrafficSaver.formatBytes(freedBytes)
                                            + " · локально: " + org.colgram.core.ColgramTrafficSaver.formatBytes(remainingBytes),
                                    false);
                        }));
                return;
            } else if (position == cloudVaultRow) {
                showCloudVaultSheet();
                return;
            } else if (position == fakeChatStealthRow) {
                Context ctx = getContext();
                boolean next = !org.colgram.core.ColgramFakeChatStore.isStealthModeEnabled(ctx);
                org.colgram.core.ColgramFakeChatStore.setStealthModeEnabled(ctx, next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                return;
            } else if (position == fakeChatSoundsRow) {
                Context ctx = getContext();
                boolean next = !org.colgram.core.ColgramFakeChatStore.isSoundsEnabled(ctx);
                org.colgram.core.ColgramFakeChatStore.setSoundsEnabled(ctx, next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                return;
            } else if (position == fakeChatWallpaperRow) {
                boolean next = !ColgramConfig.isChatWallpaperEnabled();
                ColgramConfig.setChatWallpaperEnabled(next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                return;
            } else if (position == aboutChangelogRow) {
                showChangelogSheet();
                return;
            } else if (position == aboutDiagnosticsRow) {
                exportDiagnosticsReport();
                return;
            } else if (position == guidesHubRow) {
                ColgramGuideSheet.showAllGuidesHub(getParentActivity(), this);
                return;
            } else if (position == designStudioRow) {
                presentFragment(new ColgramDesignStudioActivity());
                return;
            } else if (position == privacyAdvancedToggleRow) {
                privacyAdvancedExpanded = !privacyAdvancedExpanded;
                updateRows();
                return;
            } else if (position == networkAdvancedToggleRow) {
                networkAdvancedExpanded = !networkAdvancedExpanded;
                updateRows();
                return;
            } else if (position == storageAdvancedToggleRow) {
                storageAdvancedExpanded = !storageAdvancedExpanded;
                updateRows();
                return;
            } else if (position == toolsAdvancedToggleRow) {
                toolsAdvancedExpanded = !toolsAdvancedExpanded;
                updateRows();
                return;
            } else if (position == premiumRow) {
                presentFragment(new ColgramPremiumActivity());
                return;
            } else if (position == localProfileRow) {
                presentFragment(new ColgramLocalProfileActivity());
                return;
            } else if (position == fakeChatToggleRow) {
                boolean val = !ColgramConfig.isFakeChatEnabled();
                ColgramConfig.setFakeChatEnabled(val);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(val);
                if (fakeChatListRow >= 0) {
                    safeNotifyItemChanged(fakeChatListRow);
                }
                ColgramUiKit.showNotice(this, R.drawable.msg_secret,
                        val ? "Локальный фейк-чат (Песочница) включён"
                                : "Локальный фейк-чат скрыт из меню чатов",
                        false);
                return;
            } else if (position == fakeChatListRow) {
                presentFragment(new ColgramFakeChatListActivity());
                return;
            } else if (position == filesHubRow) {
                presentFragment(new ColgramFilesActivity());
                return;
            } else if (position == storageCapRow) {
                showStorageCapSelector();
                return;
            } else if (position == infiniteStorageRow) {
                boolean val = !org.colgram.core.ColgramStorageCapEnforcer.isSingularInfiniteModeEnabled();
                org.colgram.core.ColgramStorageCapEnforcer.setSingularInfiniteModeEnabled(getParentActivity(), val);
                org.colgram.core.ColgramInfiniteStorage.setEnabled(getParentActivity(), val);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(val);
                if (storageCapRow >= 0) safeNotifyItemChanged(storageCapRow);
                if (infiniteStorageTrimNowRow >= 0) safeNotifyItemChanged(infiniteStorageTrimNowRow);
                ColgramUiKit.showNotice(this, R.drawable.msg_folders,
                        val ? "Бесконечное хранилище (≤ " + ColgramShieldConfig.getStorageHardCapMb() + " МБ на диске, анти-удаление защищено) включено"
                                : "Локальный кэш без жёсткого лимита включён",
                        false);
                return;
            } else if (position == lazyShadowVaultRow) {
                boolean val = !ColgramShieldConfig.isLazyShadowVaultEnabled();
                ColgramShieldConfig.setLazyShadowVaultEnabled(val);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(val);
                return;
            } else if (position == malwareShieldRow) {
                boolean val = !ColgramShieldConfig.isMalwareDownloadShieldEnabled();
                ColgramShieldConfig.setMalwareDownloadShieldEnabled(val);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(val);
                return;
            } else if (position == spamGuardMasterRow) {
                boolean val = !ColgramConfig.isSpamGuardEnabled();
                ColgramConfig.setSpamGuardEnabled(val);
                ColgramNativeColemailerBridge.invalidateAntiPingCaches();
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(val);
                return;
            } else if (position == antiPingBigGroupsRow) {
                boolean val = !ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled();
                ColgramShieldConfig.setAntiPingStrangersBigGroupsEnabled(val);
                ColgramNativeColemailerBridge.invalidateAntiPingCaches();
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(val);
                return;
            } else if (position == collapseSpamPingsRow) {
                boolean val = !ColgramShieldConfig.isCollapseSpamPingsEnabled();
                ColgramShieldConfig.setCollapseSpamPingsEnabled(val);
                ColgramNativeColemailerBridge.invalidateAntiPingCaches();
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(val);
                return;
            } else if (position == autoClearMentionsRow) {
                boolean val = !ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled();
                ColgramShieldConfig.setAntiPingAutoClearServerMentionsEnabled(val);
                ColgramNativeColemailerBridge.invalidateAntiPingCaches();
                if (val) {
                    ColgramNativeColemailerBridge.reconcilePendingMentionsOnConnect(currentAccount, true);
                }
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(val);
                return;
            } else if (position == defenderRow) {
                presentFragment(new ColgramDefenderActivity());
                return;
            } else if (position == antiSpamRow) {
                presentFragment(new ColgramAntiSpamActivity());
                return;
            } else if (position == colemailerBroadcastRow) {
                presentFragment(new ColgramBroadcastActivity());
                return;
            } else if (position == colemailerCommandsRow) {
                boolean val = !ColgramConfig.isColemailerCommandsEnabled();
                ColgramConfig.setColemailerCommandsEnabled(val);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(val);
                return;
            } else if (position == autoReplyRow) {
                presentFragment(new ColgramAutoReplyActivity());
                return;
            } else if (position == tempMailRow) {
                presentFragment(new ColgramTempMailActivity());
                return;
            } else if (position == versionsRow) {
                presentFragment(new ColgramVersionsActivity());
                return;
            }
            if (position == ipv6BypassRow || position == dcRemapRow) {
                Context routeContext = getContext();
                if (routeContext != null) {
                    cancelWarp(routeContext);
                    stopSubscriptionTunnel(routeContext);
                    org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(routeContext);
                }
                ColgramRouteEpoch.next();
                ColgramProxyManager.cancelProxySelection();
            }
            if (position == cloudflareWarpRow) {
                openCloudflareWarp();
            } else if (position == subscriptionRow) {
                subscription.showMenu();
            } else if (position == subscriptionNodeRow) {
                subscription.showNodes();
            } else if (position == publicProxyRow) {
                if (ColgramProxyManager.isProxySelectionPending()) {
                    ColgramRouteEpoch.next();
                    ColgramProxyManager.cancelProxySelection();
                } else {
                    Context routeContext = getContext();
                    if (routeContext != null) {
                        cancelWarp(routeContext);
                        stopSubscriptionTunnel(routeContext);
                        org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(routeContext);
                    }
                    ColgramProxyManager.selectPublicProxy(getContext());
                }
                refreshSettings();
            } else if (position == callsRow) {
                ColgramCallRoutes.showPicker(getParentActivity(), this::refreshSettings);
            } else if (position == browserRow) {
                ColgramBrowserRoutes.showPicker(getParentActivity(), this::refreshSettings);
            } else if (position == directConnectionRow) {
                selectDirectConnection();
            } else if (position == dataSettingsRow) {
                presentFragment(new DataSettingsActivity());
            } else if (position == cacheSettingsRow) {
                presentFragment(new CacheControlActivity());
            } else if (position == cloakEnabledRow) {
                boolean val = !ColgramConfig.isCloakEnabled();
                ColgramConfig.setCloakEnabled(val);
                boolean live = ConnectionsManager.colgramReloadDeviceIdentity();
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                if (cloakModelRow >= 0) {
                    safeNotifyItemChanged(cloakModelRow);
                }
                if (sessionHygieneRow >= 0) {
                    safeNotifyItemChanged(sessionHygieneRow);
                }
                if (live) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_secret, val
                            ? "Маскировка включена и применена: " + ConnectionsManager.colgramGetLiveWireIdentity()
                            : "Маскировка отключена (реальное устройство): " + ConnectionsManager.colgramGetLiveWireIdentity(), false);
                } else {
                    promptRestartForCloakChange((val ? "Маскировка включена (" : "Маскировка отключена (")
                            + ConnectionsManager.colgramGetConfiguredWireModel()
                            + " · " + ConnectionsManager.colgramGetConfiguredWireSystemVersion()
                            + "). Перезапустите Colgram, чтобы tgnet применил новый отпечаток устройства.");
                }
            } else if (position == cloakModelRow) {
                showModelSelector();
            } else if (position == sessionHygieneRow) {
                ColgramPreLoginCloakSheet.show(this, this::refreshSettings);
            } else if (position == antiDeleteRow) {
                boolean val = !ColgramConfig.isAntiDeleteEnabled();
                ColgramConfig.setAntiDeleteEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == preserveMediaRow) {
                boolean val = !ColgramConfig.isPreserveMediaEnabled();
                ColgramConfig.setPreserveMediaEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == antiDeleteMaxMediaRow) {
                showAntiDeleteMaxMediaSelector();
            } else if (position == antiDeleteGroupsChannelsMediaRow) {
                boolean val = !ColgramConfig.isAntiDeleteGroupsChannelsMediaEnabled();
                ColgramConfig.setAntiDeleteGroupsChannelsMediaEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == autoPinNeverExpireRow) {
                boolean val = !ColgramConfig.isAutoPinNeverExpire();
                ColgramConfig.setAutoPinNeverExpire(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == editHistoryRow) {
                boolean val = !ColgramConfig.isEditHistoryEnabled();
                ColgramConfig.setEditHistoryEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == antiDeleteHighlightRow) {
                boolean val = !ColgramConfig.isAntiDeleteHighlightEnabled();
                ColgramConfig.setAntiDeleteHighlightEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == antiDeleteWipeRow) {
                boolean val = !ColgramConfig.isAntiDeleteWipeEnabled();
                ColgramConfig.setAntiDeleteWipeEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == antiDeleteSelfRow) {
                boolean val = !ColgramConfig.isAntiDeleteSelfEnabled();
                ColgramConfig.setAntiDeleteSelfEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == autoHidePhoneRow) {
                boolean val = !ColgramConfig.isAutoHidePhoneEnabled();
                ColgramConfig.setAutoHidePhoneEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == saveOneTimeMediaRow) {
                boolean val = !ColgramConfig.isSaveOneTimeMediaEnabled();
                ColgramConfig.setSaveOneTimeMediaEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == hideScreenshotNotifyRow) {
                boolean val = !ColgramConfig.isHideScreenshotNotifyEnabled();
                ColgramConfig.setHideScreenshotNotifyEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == forwardNoQuoteRow) {
                boolean val = !ColgramConfig.isForwardNoQuoteEnabled();
                ColgramConfig.setForwardNoQuoteEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == showMessageSecondsRow) {
                boolean val = !ColgramConfig.isShowMessageSecondsEnabled();
                ColgramConfig.setShowMessageSecondsEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == showMessageIdRow) {
                boolean val = !ColgramConfig.isShowMessageIdEnabled();
                ColgramConfig.setShowMessageIdEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == quickBarRow) {
                boolean val = !ColgramConfig.isQuickBarEnabled();
                ColgramConfig.setQuickBarEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                ColgramUiKit.showNotice(this, R.drawable.msg_list,
                        val ? "Панель быстрого доступа включена" : "Панель быстрого доступа скрыта",
                        false);
            } else if (position == bottomBarRow) {
                ColgramBottomBarConfig.showEditorSheet(this, () -> {
                    if (bottomBarRow >= 0) {
                        safeNotifyItemChanged(bottomBarRow);
                    }
                });
            } else if (position == colgramNotificationsRow) {
                presentFragment(new ColgramNotificationsActivity());
            } else if (position == filterOtherTgAppsRow) {
                boolean val = !ColgramConfig.isFilterOtherTelegramAppsEnabled();
                ColgramConfig.setFilterOtherTelegramAppsEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == excludeStockTgFromVpnRow) {
                boolean val = !ColgramConfig.isExcludeStockTelegramFromVpn();
                ColgramConfig.setExcludeStockTelegramFromVpn(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                ColgramUiKit.showNotice(this, R.drawable.outline_shield_check,
                        val ? "Обычный Telegram исключён из VPN/обхода (применится при переподключении)"
                                : "Обычный Telegram снова идёт через VPN/обход (применится при переподключении)",
                        false);
            } else if (position == antiReactionsRow) {
                ColgramAntiReactionsHelper.showAntiReactionsSettingsSheet(this, () -> {
                    if (antiReactionsRow >= 0) {
                        safeNotifyItemChanged(antiReactionsRow);
                    }
                });
            } else if (position == maxAnonymityRow) {
                boolean val = !ColgramConfig.isMaxAnonymityEnabled();
                ColgramConfig.setMaxAnonymityEnabled(val);
                boolean live = ConnectionsManager.colgramReloadDeviceIdentity();
                if (val) {
                    ColgramQuickBarView.triggerGhostOfflineAllAccounts();
                } else if (!ColgramConfig.isGhostReadEnabled()) {
                    ColgramQuickBarView.flushPendingLocalReadsAllAccounts();
                }
                refreshSettings();
                ColgramQuickBarView.notifyExternalStateChanged();
                ColgramBottomBarConfig.notifyStateRefreshed();
                if (!live) {
                    promptRestartForCloakChange("Режим максимальной анонимности сохранён. Перезапустите Colgram, чтобы tgnet обновил параметры сессии.");
                }
            } else if (position == ghostReadRow) {
                boolean val = !ColgramConfig.isGhostReadEnabled();
                ColgramConfig.setGhostReadEnabled(val);
                if (!val) {
                    ColgramQuickBarView.flushPendingLocalReadsAllAccounts();
                }
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                ColgramQuickBarView.notifyExternalStateChanged();
                ColgramBottomBarConfig.notifyStateRefreshed();
            } else if (position == ghostAutoFlushRow) {
                boolean val = !ColgramConfig.isGhostAutoFlushOnDisableEnabled();
                ColgramConfig.setGhostAutoFlushOnDisableEnabled(val);
                if (val && !ColgramConfig.isGhostReadEnabled()) {
                    ColgramQuickBarView.flushPendingLocalReadsAllAccounts();
                }
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == ghostTypingRow) {
                boolean val = !ColgramConfig.isGhostTypingEnabled();
                ColgramConfig.setGhostTypingEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == ghostOnlineRow) {
                boolean val = !ColgramConfig.isGhostOnlineEnabled();
                ColgramConfig.setGhostOnlineEnabled(val);
                if (val) {
                    ColgramQuickBarView.triggerGhostOfflineAllAccounts();
                } else if (!ColgramConfig.isGhostReadEnabled()) {
                    ColgramQuickBarView.flushPendingLocalReadsAllAccounts();
                }
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                if (alwaysOnlineRow >= 0) {
                    safeNotifyItemChanged(alwaysOnlineRow);
                }
                ColgramQuickBarView.notifyExternalStateChanged();
                ColgramBottomBarConfig.notifyStateRefreshed();
            } else if (position == alwaysOnlineRow) {
                boolean val = !ColgramConfig.isAlwaysOnlineEnabled();
                ColgramConfig.setAlwaysOnlineEnabled(val);
                if (val) {
                    ColgramQuickBarView.triggerAlwaysOnlineAllAccounts();
                }
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                if (ghostOnlineRow >= 0) {
                    safeNotifyItemChanged(ghostOnlineRow);
                }
                ColgramQuickBarView.notifyExternalStateChanged();
                ColgramBottomBarConfig.notifyStateRefreshed();
                ColgramUiKit.showNotice(this, R.drawable.msg_online,
                        val ? "Вечно в сети ВКЛ (режим «Скрывать онлайн» отключён)"
                                : "Вечно в сети ВЫКЛ",
                        false);
            } else if (position == observedLastSeenRow) {
                boolean val = !ColgramConfig.isObservedLastSeenEnabled();
                ColgramConfig.setObservedLastSeenEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                org.telegram.messenger.NotificationCenter.getInstance(currentAccount).postNotificationName(
                        org.telegram.messenger.NotificationCenter.updateInterfaces,
                        org.telegram.messenger.MessagesController.UPDATE_MASK_STATUS);
            } else if (position == presenceWatchlistRow) {
                ColgramPresenceMonitorSheet.showWatchlistManager(this, currentAccount);
                return;
            } else if (position == stealthStoriesRow) {
                boolean val = !ColgramConfig.isStealthStoriesEnabled();
                ColgramConfig.setStealthStoriesEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == hidePhoneLocalRow) {
                boolean val = !ColgramConfig.isHidePhoneLocalEnabled();
                ColgramConfig.setHidePhoneLocalEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == contactSyncOptInRow) {
                boolean val = !ColgramConfig.isContactSyncOptInEnabled();
                ColgramConfig.setContactSyncOptInEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                ColgramUiKit.showNotice(this, R.drawable.msg_contacts,
                        val ? "Синхронизация контактов разрешена"
                                : "Синхронизация контактов отключена (телефонная книга не отправляется)",
                        false);
            } else if (position == bypassFlagSecureRow) {
                boolean val = !ColgramConfig.isBypassFlagSecureEnabled();
                ColgramConfig.setBypassFlagSecureEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == confirmCallsRow) {
                boolean val = !ColgramConfig.isConfirmCallsEnabled();
                ColgramConfig.setConfirmCallsEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == confirmStickersRow) {
                boolean val = !ColgramConfig.isConfirmStickersEnabled();
                ColgramConfig.setConfirmStickersEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == confirmLinksRow) {
                boolean val = !ColgramConfig.isConfirmLinksEnabled();
                ColgramConfig.setConfirmLinksEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == dohRow) {
                boolean val = !ColgramConfig.isDohEnabled();
                ColgramConfig.setDohEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == builtinProxyRow) {
                boolean val = !ColgramConfig.isBuiltinProxyEnabled();
                ColgramConfig.setBuiltinProxyEnabled(val);
                if (val) ColgramProxyManager.refreshProxySourcesInBackground(getContext(), this::refreshSettings);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == proxyBrowserRow) {
                boolean val = !ColgramConfig.isProxyBrowserEnabled();
                ColgramConfig.setProxyBrowserEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == currentProxyRow) {
                showPublicProxyNodes();
            } else if (position == ownProxyRow) {
                // Telegram's own proxy screen, reached from Colgram. It is where a proxy gets
                // entered properly - by t.me/proxy, t.me/webproxy or t.me/socks link, or by
                // hand - including a WebSocket (wss) proxy, the one kind that gets through an
                // IP-level block with no VPN and no server of your own. Colgram only ever
                // offered its own list here, so that mechanism was unreachable from this app.
                presentFragment(new ProxyListActivity());
            } else if (position == autoProxyRow) {
                boolean val = !ColgramConfig.isAutoProxyEnabled();
                ColgramConfig.setAutoProxyEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                if (val) {
                    ColgramProxyManager.triggerImmediateL3RelayRefresh();
                    ColgramProxyManager.checkPoolNow(false);
                }
            } else if (position == dcRemapRow) {
                boolean remap = !ColgramConfig.isDcRemapEnabled();
                ColgramConfig.setDcRemapEnabled(remap);
                ColgramProxyManager.applyDcRemapFromUser(remap);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(remap);
                }
                ColgramUiKit.showNotice(this, R.drawable.msg_speed, remap
                        ? "Telegram будет звонить на тот свой адрес, который отвечает. Это не прокси: между тобой и Telegram остаётся только Telegram."
                        : "Прямой выбор адреса выключен.",
                        false);
            } else if (position == ipv6BypassRow) {
                boolean val = !ColgramConfig.isIpv6BypassEnabled();
                ColgramConfig.setIpv6BypassEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                // The strategy is read when tgnet re-evaluates the network, so nudge it here -
                // otherwise the switch only takes effect after the next connection change.
                ColgramProxyManager.recheckConnectionNow();
                ColgramUiKit.showNotice(this, R.drawable.msg_online, val
                        ? "Telegram будет дёргать только IPv6-адреса центров. Нужно, чтобы в сети был рабочий IPv6."
                        : "Вернулись к IPv4.",
                        false);
            } else if (position == relayUrlRow) {
                editRelayUrl();
            } else if (position == proxyStatusRow) {
                ColgramProxyManager.checkPoolNow(true);
                if (getParentActivity() != null) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_info,
                            "Проверяю прокси через нативный чекер Telegram…", false);
                }
                // A sweep is up to 8 handshakes, and an unreachable host only reports after the
                // checker's own timeout, so refreshing at 4 s used to show the old numbers.
                uiHandler.removeCallbacks(proxyCheckRefreshRunnable);
                uiHandler.postDelayed(proxyCheckRefreshRunnable, 15000L);
            } else if (position == sandboxStorageRow) {
                boolean val = !ColgramConfig.isSandboxStorageEnabled();
                ColgramConfig.setSandboxStorageEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
            } else if (position == systemDpiRow) {
                toggleSystemDpiFromSettings();
            } else if (position == dpiBypassRow) {
                ColgramProxyManager.recheckBypassListener();
                if (isAndroidVpnActive()) {
                    ColgramUiKit.showNotice(this, R.drawable.outline_shield_check,
                            "Внешний VPN активен — локальный обход на паузе", false);
                } else if (ColgramDpiBypass.isStrictL3WhitelistDetected()
                        && !ColgramDpiBypass.isL3RelayCascadeActive()
                        && ColgramDpiBypass.isL3SearchExhausted()) {
                    showStrictL3RecoverySheet();
                } else {
                    ColgramUiKit.showNotice(this, R.drawable.outline_shield_check,
                            "Перезапускаю локальный обходник DPI (127.0.0.1)…", false);
                }
                uiHandler.removeCallbacks(refreshVisibleNetworkState);
                uiHandler.postDelayed(refreshVisibleNetworkState, 350L);
            } else if (position == accountVaultRow) {
                ColgramAccountSwitcherHelper.showAccountVaultSheet(this, currentAccount);
            } else if (position == accountExportImportRow) {
                ColgramAccountSwitcherHelper.showAccountExportImportSheet(this);
            } else if (position == liveWallpaperRow) {
                showLiveWallpaperPicker();
            } else if (position == menuEffectsRow) {
                Context ctx = getContext();
                if (ctx != null) {
                    org.colgram.core.ColgramDesignConfig.init(ctx);
                }
                boolean next = !org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled();
                org.colgram.core.ColgramDesignConfig.setMenuEffectsEnabled(next);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(next);
                }
                try {
                    org.telegram.messenger.NotificationCenter.getGlobalInstance().postNotificationName(
                            org.telegram.messenger.NotificationCenter.didSetNewWallpapper);
                    org.telegram.messenger.NotificationCenter.getGlobalInstance().postNotificationName(
                            org.telegram.messenger.NotificationCenter.didSetNewTheme,
                            Theme.isCurrentThemeNight(), true, false);
                } catch (Throwable ignored) {}
                if (listView != null) {
                    for (int i = 0; i < listView.getChildCount(); i++) {
                        View ch = listView.getChildAt(i);
                        if (ch instanceof ColgramMenuChrome.HeroBannerCell) {
                            ((ColgramMenuChrome.HeroBannerCell) ch).updateTheme();
                        } else if (ch instanceof ColgramUiKit.LiveTelemetryCardView) {
                            ((ColgramUiKit.LiveTelemetryCardView) ch).bindTheme();
                            ((ColgramUiKit.LiveTelemetryCardView) ch).refreshTelemetry();
                        }
                    }
                    listView.invalidate();
                }
            } else if (position == alwaysBackgroundRow) {
                boolean val = !ColgramConfig.isAlwaysBackgroundEnabled();
                ColgramConfig.setAlwaysBackgroundEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                if (val && getContext() != null) {
                    org.colgram.core.ColgramForegroundService.start(getContext());
                    org.colgram.core.ColgramBootJobService.schedule(getContext());
                }
            } else if (position == pinnedBgNotificationRow) {
                boolean val = !ColgramConfig.isPinnedBackgroundNotificationEnabled();
                ColgramConfig.setPinnedBackgroundNotificationEnabled(val);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(val);
                }
                if (getContext() != null) {
                    org.colgram.core.ColgramForegroundService.syncNotificationPolicy(getContext());
                }
            } else if (position == batteryAutostartRow || position == batteryExemptionStatusRow) {
                openBatteryAndAutostartSettings();
            } else if (position == settingsBackupRow) {
                showSettingsBackupDialog();
            } else if (position == pluginsRow) {
                presentFragment(new ColgramPluginsActivity());
            } else if (position == botRealtimeRow) {
                // The cell shows "realtime", the preference stores "passive" — they are opposites.
                boolean passive = !ColgramBotSync.isPassiveBotMode(getContext(), currentAccount);
                ColgramBotSync.setPassiveBotMode(getContext(), currentAccount, passive);
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(!passive);
                }
            } else if (position == botTestRow) {
                // "Connection error when I save the bot name" is not diagnosable from a toast that
                // only says that. This runs the same calls the profile screen runs - read the name
                // and description, write them straight back unchanged - and reports each one with
                // the server's own reason and how long it took.
                if (getParentActivity() != null) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_bots, "Проверяю Bot API…", false);
                }
                ColgramBotSync.selfTestBotApi(getContext(), currentAccount, text -> {
                    if (destroyed || isFinishing()) return;
                    lastBotTestReport = text;
                    safeNotifyItemChanged(botTestRow);
                    android.app.Activity act = getParentActivity();
                    if (act == null || act.isFinishing() || act.isDestroyed()) return;
                    ColgramUiKit.showInfoSheet(
                            act,
                            resourceProvider,
                            R.drawable.msg_bots,
                            "Bot API",
                            text,
                            "Ок",
                            null,
                            null,
                            null,
                            true
                    );
                });
            } else if (position == postButtonsRow) {
                ColgramPostButtonsSheet.showGlobalSetup(this);
            }
        });

        listView.setOnItemLongClickListener((view, position) -> {
            if (position != cloudflareWarpRow) return false;
            showWarpRelayDialog();
            return true;
        });
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        screenVisible = true;
        String resumedNetState = buildVisibleNetworkState();
        boolean netStateChanged = !resumedNetState.equals(lastVisibleNetworkState);
        lastVisibleNetworkState = resumedNetState;
        if (listAdapter != null) {
            if (isListBusy()) {
                pendingNotifyAll = true;
                pendingNotifyRows.clear();
                if (listView.isComputingLayout()) {
                    schedulePendingNotifications();
                }
            } else {
                if (netStateChanged) {
                    if (heroBannerRow >= 0) safeNotifyItemChanged(heroBannerRow);
                    if (catNetworkRow >= 0) safeNotifyItemChanged(catNetworkRow);
                    if (cloudflareWarpRow >= 0) safeNotifyItemChanged(cloudflareWarpRow);
                    if (directConnectionRow >= 0) safeNotifyItemChanged(directConnectionRow);
                    if (dpiBypassRow >= 0) safeNotifyItemChanged(dpiBypassRow);
                    if (systemDpiRow >= 0) safeNotifyItemChanged(systemDpiRow);
                }
                if (localProfileRow >= 0) safeNotifyItemChanged(localProfileRow);
                if (fakeChatToggleRow >= 0) safeNotifyItemChanged(fakeChatToggleRow);
                if (fakeChatListRow >= 0) safeNotifyItemChanged(fakeChatListRow);
                if (antiReactionsRow >= 0) safeNotifyItemChanged(antiReactionsRow);
                if (batteryAutostartRow >= 0) safeNotifyItemChanged(batteryAutostartRow);
                if (category == CATEGORY_HUB && getContext() != null) {
                    boolean shouldShowBatteryRow = !org.colgram.core.ColgramPowerGuard.isBatteryExemptionGranted(getContext());
                    if (shouldShowBatteryRow != (batteryExemptionStatusRow >= 0)) {
                        updateRows();
                        safeNotifyDataSetChanged();
                    }
                }
            }
        }
        uiHandler.removeCallbacks(refreshVisibleNetworkState);
        boolean needNetPoll = category == CATEGORY_HUB || category == CATEGORY_NETWORK
                || warpOperationsGate.isPending()
                || org.colgram.core.ColgramWarpTunnel.isReconnecting();
        if (needNetPoll && !org.telegram.messenger.ApplicationLoader.mainInterfacePaused) {
            uiHandler.postDelayed(refreshVisibleNetworkState, NETWORK_STATE_POLL_INTERVAL_MS);
        }
    }

    @Override
    public void onPause() {
        screenVisible = false;
        uiHandler.removeCallbacks(refreshVisibleNetworkState);
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        screenVisible = false;
        pendingNotifyAll = false;
        pendingNotifyScheduled = false;
        pendingNotifyRows.clear();
        if (listView != null) {
            listView.removeCallbacks(flushPendingNotifications);
        }
        uiHandler.removeCallbacksAndMessages(null);
        subscription.abandonConsent();
        if (waitingWarpConsent >= 0 && warpOperationsGate.isCurrent(waitingWarpConsent)
                && warpOperationsGate.isPending()) {
            Context context = getContext();
            if (context != null) cancelWarp(context);
        }
        super.onFragmentDestroy();
    }

    private void refreshSettings() {
        if (destroyed || isFinishing() || listAdapter == null || getParentActivity() == null) return;
        lastVisibleNetworkState = buildVisibleNetworkState();
        safeNotifyItemRangeChanged(0, rowCount);
    }

    private void showSettingsBackupDialog() {
        android.app.Activity act = getParentActivity();
        if (isFinishing() || act == null || act.isFinishing() || act.isDestroyed() || getVisibleDialog() != null) return;
        final Context appCtx = act.getApplicationContext();
        final java.io.File backupFile = new java.io.File(ColgramStorageSandbox.getRootPath(appCtx), "colgram_settings_backup.colgram-settings");
        java.util.List<ColgramUiKit.ChoiceItem> items = new java.util.ArrayList<>(11);
        items.add(ColgramUiKit.ChoiceItem.of("Экспорт всех настроек (.colgram-settings)", "Дизайн, панель, приватность, ИИ, папки · без секретов", R.drawable.msg_forward));
        items.add(ColgramUiKit.ChoiceItem.of("Импорт настроек (.colgram-settings)", "Перенос всех настроек Colgram на новое устройство", R.drawable.msg_download));
        items.add(ColgramUiKit.ChoiceItem.of("Сохранить ВСЕ аккаунты и данные в Documents/ColgramBackup", "AES-256 · портативный сейф", R.drawable.msg_archive));
        items.add(ColgramUiKit.ChoiceItem.of("Восстановить ВСЕ аккаунты и данные из файла (.cgb)", "Импорт через SAF", R.drawable.msg_download));
        items.add(ColgramUiKit.ChoiceItem.of("Перенести на другой телефон (экспорт .cgb с паролем)", "Зашифрованный перенос аккаунтов", R.drawable.msg_forward));
        items.add(ColgramUiKit.ChoiceItem.of("Экспорт настроек в локальный файл: " + backupFile.getName(), null, R.drawable.msg_view_file));
        items.add(ColgramUiKit.ChoiceItem.of("Импорт настроек из локального файла: " + backupFile.getName(), null, R.drawable.msg_view_file));
        items.add(ColgramUiKit.ChoiceItem.of("Копировать JSON настроек в буфер обмена", null, R.drawable.msg_copy));
        items.add(ColgramUiKit.ChoiceItem.of("Восстановить JSON настроек из буфера обмена", null, R.drawable.msg_edit));
        items.add(ColgramUiKit.ChoiceItem.of("Зашифрованный экспорт настроек в буфер (AES-256)", null, R.drawable.msg_secret));
        items.add(ColgramUiKit.ChoiceItem.of("Импорт зашифрованного бэкапа из буфера", null, R.drawable.msg_secret));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_archive,
                "Экспорт и бэкап настроек Colgram",
                "Формат .colgram-settings переносит все настройки без токенов и аккаунтов",
                items,
                which -> {
                    try {
                        if (which == 0) {
                            showSettingsExportOptionsSheet(act);
                        } else if (which == 1) {
                            ColgramAccountSwitcherHelper.launchSettingsImport(act, () -> {
                                if (!isFinishing()) refreshSettings();
                            });
                        } else if (which == 2) {
                            promptDocumentsBackupPassphrase(act, appCtx);
                        } else if (which == 3) {
                            ColgramAccountSwitcherHelper.launchPersistentBackupRestore(act);
                        } else if (which == 4) {
                            promptPortableVaultPassphrase(act);
                        } else if (which == 5) {
                            warpOperations.execute(() -> {
                                try {
                                    java.io.File written = ColgramSettingsBackup.exportToFile(appCtx, backupFile);
                                    uiHandler.post(() -> {
                                        if (destroyed || isFinishing()) return;
                                        ColgramUiKit.showNotice(this, R.drawable.msg_archive,
                                                "Сохранено: " + written.getAbsolutePath(), false);
                                    });
                                } catch (Throwable error) {
                                    uiHandler.post(() -> {
                                        if (destroyed || isFinishing()) return;
                                        ColgramUiKit.showNotice(this, R.drawable.msg_info,
                                                "Ошибка: " + error.getMessage(), true);
                                    });
                                }
                            });
                        } else if (which == 6) {
                            warpOperations.execute(() -> {
                                try {
                                    java.io.File src = backupFile.exists()
                                            ? backupFile
                                            : new java.io.File(ColgramStorageSandbox.getRootPath(appCtx), "colgram_settings_backup.json");
                                    if (!src.exists()) {
                                        uiHandler.post(() -> {
                                            if (destroyed || isFinishing()) return;
                                            ColgramUiKit.showNotice(this, R.drawable.msg_info,
                                                    "Файл не найден: " + backupFile.getAbsolutePath(), true);
                                        });
                                        return;
                                    }
                                    int restored = ColgramSettingsBackup.importFromFile(appCtx, src);
                                    ColgramAccountSwitcherHelper.notifySettingsImportedLiveReload(appCtx);
                                    uiHandler.post(() -> {
                                        if (destroyed || isFinishing()) return;
                                        refreshSettings();
                                        ColgramUiKit.showNotice(this, R.drawable.msg_archive,
                                                "Восстановлено настроек: " + restored, false);
                                    });
                                } catch (Throwable error) {
                                    uiHandler.post(() -> {
                                        if (destroyed || isFinishing()) return;
                                        ColgramUiKit.showNotice(this, R.drawable.msg_info,
                                                "Ошибка: " + error.getMessage(), true);
                                    });
                                }
                            });
                        } else if (which == 7) {
                            warpOperations.execute(() -> {
                                try {
                                    String json = ColgramSettingsBackup.exportToJson(appCtx);
                                    uiHandler.post(() -> {
                                        if (destroyed || isFinishing()) return;
                                        AndroidUtilities.addToClipboard(json);
                                        ColgramUiKit.showNotice(this, R.drawable.msg_copy,
                                                "JSON бэкап (.colgram-settings v2) скопирован", false);
                                    });
                                } catch (Throwable error) {
                                    uiHandler.post(() -> {
                                        if (destroyed || isFinishing()) return;
                                        ColgramUiKit.showNotice(this, R.drawable.msg_info,
                                                "Ошибка: " + error.getMessage(), true);
                                    });
                                }
                            });
                        } else if (which == 8) {
                            ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                            ClipData clip = cm != null ? cm.getPrimaryClip() : null;
                            CharSequence raw = (clip != null && clip.getItemCount() > 0) ? clip.getItemAt(0).coerceToText(appCtx) : null;
                            if (raw == null || raw.length() == 0) {
                                ColgramUiKit.showNotice(this, R.drawable.msg_info, "Буфер обмена пуст", true);
                                return;
                            }
                            final String rawJson = raw.toString();
                            warpOperations.execute(() -> {
                                try {
                                    int restored = ColgramSettingsBackup.importFromJson(appCtx, rawJson);
                                    ColgramAccountSwitcherHelper.notifySettingsImportedLiveReload(appCtx);
                                    uiHandler.post(() -> {
                                        if (destroyed || isFinishing()) return;
                                        refreshSettings();
                                        ColgramUiKit.showNotice(this, R.drawable.msg_archive,
                                                "Импортировано настроек: " + restored, false);
                                    });
                                } catch (Throwable error) {
                                    uiHandler.post(() -> {
                                        if (destroyed || isFinishing()) return;
                                        ColgramUiKit.showNotice(this, R.drawable.msg_info,
                                                "Ошибка: " + error.getMessage(), true);
                                    });
                                }
                            });
                        } else if (which == 9) {
                            promptBackupPassphrase(act, true, null);
                        } else if (which == 10) {
                            ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                            ClipData clip = cm != null ? cm.getPrimaryClip() : null;
                            CharSequence raw = (clip != null && clip.getItemCount() > 0) ? clip.getItemAt(0).coerceToText(appCtx) : null;
                            if (raw == null || raw.length() == 0) {
                                ColgramUiKit.showNotice(this, R.drawable.msg_info, "Буфер обмена пуст", true);
                                return;
                            }
                            promptBackupPassphrase(act, false, raw.toString());
                        }
                    } catch (Throwable error) {
                        ColgramUiKit.showNotice(this, R.drawable.msg_info, "Ошибка: " + error.getMessage(), true);
                    }
                }
        );
    }

    private void showSettingsExportOptionsSheet(android.app.Activity act) {
        if (isFinishing() || act == null || act.isFinishing() || act.isDestroyed()) return;
        java.util.List<ColgramUiKit.ChoiceItem> opts = new java.util.ArrayList<>(2);
        opts.add(ColgramUiKit.ChoiceItem.of(
                "Стандартный экспорт (.colgram-settings)",
                "Все 9 разделов настроек без VPN-подписки, прокси и секретов",
                R.drawable.msg_check_s));
        opts.add(ColgramUiKit.ChoiceItem.of(
                "Включить подписку VPN и ручные прокси",
                "Добавляет ссылку подписки, ручные прокси и MASQUE edge (без приватных ключей)",
                R.drawable.msg_link));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_forward,
                "Экспорт настроек (.colgram-settings)",
                "Токены ботов, API-ключи и локальные пути автоматически исключаются",
                opts,
                idx -> ColgramAccountSwitcherHelper.launchSettingsExport(act, idx == 1)
        );
    }

    private void promptDocumentsBackupPassphrase(android.app.Activity act, Context appCtx) {
        if (isFinishing() || act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramUiKit.showInputSheet(
                act,
                resourceProvider,
                R.drawable.msg_archive,
                "Сохранить в Documents/ColgramBackup",
                "Зашифрованная AES-256 копия всех аккаунтов",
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
                        ColgramUiKit.showNotice(this, R.drawable.msg_info, "Минимум 4 символа", true);
                        return;
                    }
                    final char[] passChars = pass.toCharArray();
                    warpOperations.execute(() -> {
                        try {
                            for (int a = 0; a < org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT; a++) {
                                if (org.telegram.messenger.UserConfig.getInstance(a).isClientActivated()) {
                                    org.telegram.messenger.UserConfig.getInstance(a).saveConfig(true);
                                }
                            }
                            org.colgram.core.ColgramPersistentBackup.BackupResult res =
                                    org.colgram.core.ColgramPersistentBackup.backupNow(appCtx, passChars);
                            uiHandler.post(() -> {
                                if (destroyed || isFinishing()) return;
                                ColgramUiKit.showNotice(
                                        this,
                                        res.success ? R.drawable.msg_archive : R.drawable.msg_info,
                                        res.success ? ("Сохранено (" + res.accountCount + " акк.) -> " + res.location)
                                                : ("Ошибка: " + res.error),
                                        !res.success
                                );
                            });
                        } finally {
                            java.util.Arrays.fill(passChars, '\0');
                        }
                    });
                },
                null,
                null
        );
    }

    private void promptPortableVaultPassphrase(android.app.Activity act) {
        if (isFinishing() || act == null || act.isFinishing() || act.isDestroyed()) return;
        ColgramUiKit.showInputSheet(
                act,
                resourceProvider,
                R.drawable.msg_forward,
                "Перенос всех аккаунтов (.cgb)",
                "Создаст зашифрованный архив для переноса на новое устройство",
                "Придумайте пароль (AES-256)",
                null,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                true,
                !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure(),
                true,
                "Сохранить файл",
                rawPass -> {
                    String pass = rawPass != null ? rawPass : "";
                    if (pass.length() < 4) {
                        ColgramUiKit.showNotice(this, R.drawable.msg_info, "Минимум 4 символа", true);
                        return;
                    }
                    ColgramAccountSwitcherHelper.launchPersistentBackupExport(act, pass.toCharArray());
                },
                null,
                null
        );
    }

    private void promptBackupPassphrase(Context ctx, boolean exportMode, String clipboardPayload) {
        android.app.Activity act = getParentActivity();
        if (isFinishing() || act == null || act.isFinishing() || act.isDestroyed()) return;
        final Context appCtx = act.getApplicationContext();
        ColgramUiKit.showInputSheet(
                act,
                resourceProvider,
                R.drawable.msg_secret,
                exportMode ? "Зашифровать настройки (AES-256)" : "Расшифровать бэкап (AES-256)",
                exportMode ? "Зашифрованный AES-256-GCM JSON будет скопирован в буфер обмена" : "Введите пароль от зашифрованного бэкапа",
                "Пароль для шифрования AES-256-GCM",
                null,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                true,
                !org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure(),
                true,
                "OK",
                rawPass -> {
                    String pass = rawPass != null ? rawPass : "";
                    if (pass.isEmpty()) {
                        ColgramUiKit.showNotice(this, R.drawable.msg_info, "Введите пароль", true);
                        return;
                    }
                    final char[] chars = pass.toCharArray();
                    warpOperations.execute(() -> {
                        try {
                            if (exportMode) {
                                String enc = ColgramSettingsBackup.exportEncrypted(appCtx, chars);
                                uiHandler.post(() -> {
                                    if (destroyed || isFinishing()) return;
                                    AndroidUtilities.addToClipboard(enc);
                                    ColgramUiKit.showNotice(this, R.drawable.msg_copy,
                                            "Зашифрованный AES-256 бэкап скопирован", false);
                                });
                            } else {
                                int n = ColgramSettingsBackup.importAuto(appCtx, clipboardPayload, chars);
                                ColgramAccountSwitcherHelper.notifySettingsImportedLiveReload(appCtx);
                                uiHandler.post(() -> {
                                    if (destroyed || isFinishing()) return;
                                    refreshSettings();
                                    ColgramUiKit.showNotice(this, R.drawable.msg_archive,
                                            "Расшифровано и применено: " + n, false);
                                });
                            }
                        } catch (Throwable error) {
                            uiHandler.post(() -> {
                                if (destroyed || isFinishing()) return;
                                ColgramUiKit.showNotice(this, R.drawable.msg_info,
                                        "Ошибка: " + error.getMessage(), true);
                            });
                        } finally {
                            java.util.Arrays.fill(chars, '\0');
                        }
                    });
                },
                null,
                null
        );
    }

    private void showLiveWallpaperPicker() {
        android.app.Activity act = getParentActivity();
        if (isFinishing() || act == null || act.isFinishing() || act.isDestroyed() || getVisibleDialog() != null) return;
        String[] names = {
                org.colgram.core.ColgramLiveWallpaper.styleLabel(org.colgram.core.ColgramLiveWallpaper.STYLE_OFF),
                org.colgram.core.ColgramLiveWallpaper.styleLabel(org.colgram.core.ColgramLiveWallpaper.STYLE_AURORA),
                org.colgram.core.ColgramLiveWallpaper.styleLabel(org.colgram.core.ColgramLiveWallpaper.STYLE_CYBER_GRID),
                org.colgram.core.ColgramLiveWallpaper.styleLabel(org.colgram.core.ColgramLiveWallpaper.STYLE_CONSTELLATION),
                org.colgram.core.ColgramLiveWallpaper.styleLabel(org.colgram.core.ColgramLiveWallpaper.STYLE_COLA_FIZZ)
        };
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_media_gallery,
                "Живые обои чатов",
                "GPU-эффекты для фона переписок",
                names,
                ColgramConfig.getLiveWallpaperStyle(),
                which -> {
                    ColgramConfig.setLiveWallpaperStyle(which);
                    refreshSettings();
                    org.telegram.messenger.NotificationCenter.getGlobalInstance().postNotificationName(org.telegram.messenger.NotificationCenter.didSetNewWallpapper);
                }
        );
    }

    private void openBatteryAndAutostartSettings() {
        Context ctx = getParentActivity();
        if (ctx == null) return;
        String pkg = ctx.getPackageName();
        if (android.os.Build.VERSION.SDK_INT >= 23
                && !org.colgram.core.ColgramPowerGuard.isBatteryExemptionGranted(ctx)) {
            boolean launched = false;
            try {
                android.content.Intent req = new android.content.Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                req.setData(android.net.Uri.parse("package:" + pkg));
                req.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                if (ctx.getPackageManager().resolveActivity(req, 0) != null) {
                    ctx.startActivity(req);
                    launched = true;
                }
            } catch (Throwable ignored) {}
            if (!launched) {
                try {
                    android.content.Intent list = new android.content.Intent(
                            android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                    list.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    if (ctx.getPackageManager().resolveActivity(list, 0) != null) {
                        ctx.startActivity(list);
                        launched = true;
                    }
                } catch (Throwable ignored) {}
            }
            if (launched) {
                ColgramUiKit.showNotice(this, R.drawable.settings_power,
                        "Шаг 1/2: отключите ограничение батареи. После возврата нажмите ещё раз для автозапуска.",
                        true);
                return;
            }
        }
        android.content.ComponentName[] oemAutostarts = {
                new android.content.ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                new android.content.ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                new android.content.ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
                new android.content.ComponentName("com.realme.securitycenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                new android.content.ComponentName("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
                new android.content.ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
                new android.content.ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                new android.content.ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                new android.content.ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity")
        };
        for (android.content.ComponentName cn : oemAutostarts) {
            try {
                android.content.Intent i = new android.content.Intent();
                i.setComponent(cn);
                i.putExtra("package_name", pkg);
                if (ctx.getPackageManager().resolveActivity(i, 0) != null) {
                    ColgramUiKit.showNotice(this, R.drawable.settings_power,
                            "Шаг 2/2: включите автозапуск Colgram для работы после перезагрузки.",
                            false);
                    ctx.startActivity(i);
                    return;
                }
            } catch (Throwable ignored) {}
        }
        try {
            android.content.Intent i = new android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + pkg));
            ctx.startActivity(i);
        } catch (Throwable ignored) {}
    }

    private void showPublicProxyNodes() {
        android.app.Activity act = getParentActivity();
        if (isFinishing() || act == null || act.isFinishing() || act.isDestroyed() || getVisibleDialog() != null) return;
        java.util.List<ColgramProxyManager.ProxyItem> nodes = ColgramProxyManager.getSelectableProxies();
        if (nodes.isEmpty()) {
            ColgramUiKit.showConfirmSheet(
                    act,
                    resourceProvider,
                    R.drawable.msg_online,
                    "Публичные прокси",
                    "В каталоге пока нет узлов с подтверждённым протоколом. Адрес сервера не подтверждает страну.",
                    "Проверить каталог",
                    false,
                    () -> {
                        Context context = getContext();
                        if (context != null) {
                            cancelWarp(context);
                            stopSubscriptionTunnel(context);
                            org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(context);
                        }
                        ColgramProxyManager.selectPublicProxy(getContext());
                        refreshSettings();
                    },
                    "Отмена",
                    null
            );
            return;
        }
        java.util.List<ColgramUiKit.ChoiceItem> items = new java.util.ArrayList<>(nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            ColgramProxyManager.ProxyItem node = nodes.get(i);
            String protocol = node.type == 0 ? "SOCKS5" : node.type == 1 ? "MTProto" : "WebSocket";
            items.add(new ColgramUiKit.ChoiceItem(
                    protocol + " · " + node.address + ":" + node.port,
                    "Задержка " + node.pingMs + " мс",
                    R.drawable.msg_online,
                    0,
                    false,
                    false,
                    node.pingMs + "мс"
            ));
        }
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_online,
                "Выбрать публичный узел",
                "Нажмите на узел для мгновенного переключения",
                items,
                which -> {
                    Context context = getContext();
                    if (context == null) return;
                    cancelWarp(context);
                    stopSubscriptionTunnel(context);
                    org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(context);
                    ColgramProxyManager.ProxyItem node = nodes.get(which);
                    ColgramProxyManager.selectUserProxy(context, node.address, node.port, node.secret,
                            node.type, node.user, node.password);
                    refreshSettings();
                }
        );
    }

    private void selectDirectConnection() {
        final Context context = getContext();
        if (context == null) return;
        cancelWarp(context);
        ColgramProxyManager.cancelProxySelection();
        ColgramConfig.setAutoProxyEnabled(false);
        ColgramConfig.setDcRemapEnabled(false);
        ColgramConfig.setIpv6BypassEnabled(false);
        final long token = ColgramRouteEpoch.snapshot();
        stopSubscriptionTunnel(context);
        org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(context);
        warpOperations.execute(() -> {
            if (!ColgramRouteEpoch.isCurrent(token)) return;
            ColgramProxyManager.ensureLocalBaseRoute(context);
            ColgramProxyManager.applyDcRemap(false);
            ColgramProxyManager.disableProxy(context);
            ColgramProxyManager.recheckConnectionNow();
            uiHandler.post(() -> {
                if (destroyed || isFinishing()) return;
                refreshSettings();
            });
        });
        refreshSettings();
    }

    private void showModelSelector() {
        Activity act = getParentActivity();
        if (act == null) return;
        final ColgramCloak.DeviceProfile[] profiles = ColgramCloak.getPresetProfiles();
        final int count = profiles.length;
        String currentModel = ColgramCloak.getEffectiveDeviceModel();
        java.util.List<ColgramUiKit.ChoiceItem> items = new java.util.ArrayList<>(count + 2);
        for (int i = 0; i < count; i++) {
            ColgramCloak.DeviceProfile p = profiles[i];
            boolean active = p.model.equalsIgnoreCase(currentModel);
            String sub = p.model.equalsIgnoreCase(p.displayName)
                    ? p.systemVersion
                    : (p.model + " · " + p.systemVersion);
            items.add(new ColgramUiKit.ChoiceItem(p.displayName, sub, R.drawable.msg_secret, 0, active, false, null));
        }
        items.add(new ColgramUiKit.ChoiceItem("Случайный профиль", "Выбрать случайное устройство", R.drawable.msg_retry, 0, false, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Своя модель вручную...", "Ввести произвольный model", R.drawable.msg_edit, 0, false, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_secret,
                "Выберите профиль устройства",
                "MTProto Device Cloaking",
                items,
                which -> {
                    String selectedModel;
                    String selectedSys;
                    if (which == count) {
                        ColgramCloak.DeviceProfile rnd = ColgramCloak.getRandomProfile();
                        selectedModel = rnd.model;
                        selectedSys = rnd.systemVersion;
                    } else if (which == count + 1) {
                        showCustomModelInput();
                        return;
                    } else if (which >= 0 && which < count) {
                        selectedModel = profiles[which].model;
                        selectedSys = profiles[which].systemVersion;
                    } else {
                        return;
                    }
                    ColgramConfig.setSpoofDeviceModel(selectedModel);
                    ColgramConfig.setSpoofSystemVersion(selectedSys);
                    if (!ColgramConfig.isCloakEnabled()) {
                        ColgramConfig.setCloakEnabled(true);
                        if (cloakEnabledRow >= 0) {
                            safeNotifyItemChanged(cloakEnabledRow);
                        }
                    }
                    boolean live = ConnectionsManager.colgramReloadDeviceIdentity();
                    if (cloakModelRow >= 0) {
                        safeNotifyItemChanged(cloakModelRow);
                    }
                    if (sessionHygieneRow >= 0) {
                        safeNotifyItemChanged(sessionHygieneRow);
                    }
                    if (live) {
                        ColgramUiKit.showNotice(this, R.drawable.msg_secret,
                                "Профиль применён к MTProto: " + ConnectionsManager.colgramGetLiveWireIdentity(), false);
                    } else {
                        promptRestartForCloakChange("Профиль «" + selectedModel + " (" + selectedSys
                                + ")» сохранён. Перезапустите Colgram, чтобы tgnet применил новый отпечаток устройства.");
                    }
                }
        );
    }

    private void showCustomModelInput() {
        Activity act = getParentActivity();
        if (act == null) return;
        ColgramUiKit.showInputSheet(
                act,
                resourceProvider,
                R.drawable.msg_edit,
                "Своя модель устройства",
                null,
                "Например: Google Pixel 9 Pro",
                ColgramCloak.getEffectiveDeviceModel(),
                android.text.InputType.TYPE_CLASS_TEXT,
                false,
                false,
                true,
                "Сохранить",
                raw -> {
                    String trimmed = raw == null ? "" : raw.trim();
                    if (trimmed.isEmpty()) return;
                    String model = ColgramCloak.canonicalizeModel(trimmed);
                    String sys = ColgramCloak.getSystemVersionForModel(model, ColgramConfig.getSpoofSystemVersion());
                    ColgramConfig.setSpoofDeviceModel(model);
                    ColgramConfig.setSpoofSystemVersion(sys);
                    if (!ColgramConfig.isCloakEnabled()) {
                        ColgramConfig.setCloakEnabled(true);
                    }
                    boolean live = ConnectionsManager.colgramReloadDeviceIdentity();
                    if (cloakEnabledRow >= 0) safeNotifyItemChanged(cloakEnabledRow);
                    if (cloakModelRow >= 0) safeNotifyItemChanged(cloakModelRow);
                    if (sessionHygieneRow >= 0) safeNotifyItemChanged(sessionHygieneRow);
                    if (live) {
                        ColgramUiKit.showNotice(this, R.drawable.msg_secret,
                                "Модель применена к MTProto: " + ConnectionsManager.colgramGetLiveWireIdentity(), false);
                    } else {
                        promptRestartForCloakChange("Профиль «" + model + " (" + sys
                                + ")» сохранён. Перезапустите Colgram, чтобы tgnet применил новый отпечаток устройства.");
                    }
                },
                null,
                null
        );
    }

    private void promptRestartForCloakChange(String message) {
        Activity act = getParentActivity();
        if (act == null) return;
        try {
            ColgramUiKit.showConfirmSheet(
                    act,
                    resourceProvider,
                    R.drawable.msg_secret,
                    "Маскировка устройства",
                    message,
                    "Перезапустить сейчас",
                    false,
                    () -> restartApplicationCleanly(act),
                    "Позже",
                    null
            );
        } catch (Throwable ignored) {
            ColgramUiKit.showNotice(this, R.drawable.msg_secret, message, false);
        }
    }

    private static void restartApplicationCleanly(Activity activity) {
        if (activity == null) return;
        try {
            Intent launch = activity.getPackageManager().getLaunchIntentForPackage(activity.getPackageName());
            if (launch != null) {
                Intent restart = Intent.makeRestartActivityTask(launch.getComponent());
                activity.startActivity(restart);
            }
        } catch (Throwable ignored) {}
        try {
            activity.finishAffinity();
        } catch (Throwable ignored) {}
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    /**
     * A self-hosted forwarder for the traffic tgnet cannot carry: the Bot API, the mail
     * providers and the proxy-list fetches. On a network that drops those addresses by IP and
     * where every public SOCKS list is dead, one Worker on a domain the block will not touch is
     * the difference between "сеть недоступна" and a working feature. It is not a Telegram
     * proxy and the UI says so; the worker source ships in the repo under deploy/.
     */
    /** One line for the row: the first step of the last run, or the invitation to run it. */
    private String botTestSummary() {
        if (lastBotTestReport == null || lastBotTestReport.isEmpty()) return "запустить";
        int nl = lastBotTestReport.indexOf('\n');
        return nl < 0 ? lastBotTestReport : lastBotTestReport.substring(0, nl);
    }

    private void editRelayUrl() {
        Activity ctx = getParentActivity();
        if (ctx == null) return;
        ColgramUiKit.showInputSheet(
                ctx,
                resourceProvider,
                R.drawable.msg_link2,
                "Реле-адрес",
                "Через него идут Bot API, временные почты и списки прокси, когда их адреса блокируют по IP. Трафик самого Telegram он не заменяет — для него нужен прокси или обходчик.",
                "https://имя.workers.dev",
                ColgramConfig.getRelayUrl(),
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI,
                false,
                false,
                true,
                "Сохранить",
                val -> {
                    ColgramConfig.setRelayUrl(val == null ? "" : val.trim());
                    if (relayUrlRow >= 0) safeNotifyItemChanged(relayUrlRow);
                },
                "Сбросить",
                ignored -> {
                    ColgramConfig.setRelayUrl("");
                    if (relayUrlRow >= 0) safeNotifyItemChanged(relayUrlRow);
                }
        );
    }

    /**
     * Built-in WARP. The old row just launched the official 1.1.1.1 app — the very app whose
     * pinned :2408 endpoint TSPU drops, which made the row a dead end on the networks this
     * feature exists for. Colgram now registers its own device (one HTTPS POST, keys never
     * leave the phone) and runs the tunnel through the embedded WireGuard backend, rotating
     * the UDP port when the edge stays silent.
     */
    private void showStrictL3RecoverySheet() {
        Activity act = getParentActivity();
        if (isFinishing() || act == null || act.isFinishing() || act.isDestroyed() || getVisibleDialog() != null) return;
        String msg = !ColgramDpiBypass.isInternalL3RelayRescueAllowed()
                ? "Мобильный оператор блокирует прямые соединения с Telegram (TCP SYN). "
                        + "В режиме максимальной приватности автопоиск сторонних L3-мостов отключён.\n\n"
                        + "Включите встроенный Cloudflare WARP или выберите прокси/VPN."
                : "Мобильный оператор блокирует прямые соединения с Telegram (TCP SYN), "
                        + "а доступные L3-мосты не отвечают.\n\n"
                        + "Включите встроенный Cloudflare WARP или выберите рабочий публичный прокси.";
        ColgramUiKit.showInfoSheet(
                act,
                resourceProvider,
                R.drawable.outline_shield_plain_24,
                "Оператор блокирует Telegram (TCP SYN)",
                msg,
                "Включить Cloudflare WARP",
                this::openCloudflareWarp,
                "Выбрать рабочий прокси",
                this::showPublicProxyNodes,
                false
        );
    }

    private void openCloudflareWarp() {
        final Context context = getContext();
        if (context == null || getParentActivity() == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (org.colgram.core.ColgramWarpState.shouldIgnoreRapidTap(lastWarpTapElapsedMs, now)) return;
        lastWarpTapElapsedMs = now;
        verifyWarpLiveStateAsync(context);
        if (org.colgram.core.ColgramWarpState.shouldCancelOnTap(
                ColgramConfig.isWarpEnabled(),
                warpOperationsGate.isPending(),
                org.colgram.core.ColgramWarpTunnel.isUp(),
                org.colgram.core.ColgramWarpTunnel.isReconnecting())) {
            cancelWarp(context);
            refreshSettings();
            return;
        }
        if (!org.colgram.core.ColgramWarpTunnel.isBackendAvailable()) {
            ColgramUiKit.showNotice(context, R.drawable.msg_info, "WARP-бэкенд отсутствует в этой сборке", true);
            return;
        }
        if (!warpExternalVpnConfirmed && isAndroidVpnActive()) {
            ColgramUiKit.showConfirmSheet(
                    getParentActivity(),
                    resourceProvider,
                    R.drawable.msg_info,
                    "Внешний VPN активен",
                    "Включение Cloudflare WARP займёт слот Android VPN и отключит текущий внешний VPN. Продолжить?",
                    "Заменить",
                    false,
                    () -> {
                        warpExternalVpnConfirmed = true;
                        try {
                            openCloudflareWarp();
                        } finally {
                            warpExternalVpnConfirmed = false;
                        }
                    },
                    LocaleController.getString(R.string.Cancel),
                    null
            );
            return;
        }
        allowExternalVpnReplaceForWarp = warpExternalVpnConfirmed;
        final long token = warpOperationsGate.begin();
        warpRouteEpoch = ColgramRouteEpoch.next();
        ColgramProxyManager.cancelProxySelection();
        stopSubscriptionTunnel(context);
        org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(context);
        waitingWarpConsent = token;
        // This is the desired route, not proof of a connection. It also suppresses late proxy results.
        ColgramConfig.setWarpEnabled(true);
        org.colgram.core.ColgramWarpTunnel.clearFailure();
        refreshSettings();
        warpOperations.execute(() -> {
            if (!warpRequested(token)) {
                warpOperationsGate.finish(token);
                return;
            }
            try {
                if (!org.colgram.core.ColgramMasqueNative.isAvailableForProbe()
                        && !ColgramConfig.isNetPulseMobileV2Enabled()
                        && !org.colgram.core.ColgramWarp.isRegistered()) {
                    org.colgram.core.ColgramWarp.register(context.getApplicationContext());
                }
                uiHandler.post(() -> {
                    if (destroyed || isFinishing()) {
                        warpOperationsGate.finish(token);
                        return;
                    }
                    if (warpRequested(token)) prepareAndStartWarp();
                    else warpOperationsGate.finish(token);
                });
            } catch (Throwable failure) {
                completeWarpAttempt(token, context, failure.getMessage());
            }
        });
    }

    private boolean warpRequested(long token) {
        return warpOperationsGate.isCurrent(token) && ColgramRouteEpoch.isCurrent(warpRouteEpoch) && ColgramConfig.isWarpEnabled();
    }

    private void cancelWarp(Context context) {
        ColgramRouteEpoch.next();
        warpOperationsGate.cancel();
        waitingWarpConsent = -1L;
        allowExternalVpnReplaceForWarp = false;
        ColgramConfig.setWarpEnabled(false);
        org.colgram.core.ColgramWarpTunnel.cancelPendingStart();
        final Context application = context.getApplicationContext();
        Thread stopThread = new Thread(() -> {
            if (!ColgramConfig.isWarpEnabled()) {
                org.colgram.core.ColgramWarpTunnel.stop(application);
                ColgramProxyManager.ensureLocalBaseRoute(application);
            }
            uiHandler.post(() -> {
                if (destroyed || isFinishing()) return;
                refreshSettings();
            });
        }, "colgram-warp-cancel-settings");
        stopThread.setDaemon(true);
        stopThread.start();
    }

    private void completeWarpAttempt(long token, Context context, String error) {
        uiHandler.post(() -> {
            boolean currentToken = warpOperationsGate.isCurrent(token);
            warpOperationsGate.finish(token);
            if (destroyed || isFinishing()) {
                if (currentToken) allowExternalVpnReplaceForWarp = false;
                return;
            }
            if (!currentToken || !ColgramRouteEpoch.isCurrent(warpRouteEpoch)) {
                if (currentToken) allowExternalVpnReplaceForWarp = false;
                refreshSettings();
                return;
            }
            allowExternalVpnReplaceForWarp = false;
            if (error != null || !org.colgram.core.ColgramWarpTunnel.isUp()) {
                org.colgram.core.ColgramWarpTunnel.engageBypassFailover(context, error, false);
                String failoverMsg = org.colgram.core.ColgramWarpTunnel.failoverStatus();
                if (getParentActivity() != null) {
                    ColgramUiKit.showNotice(context, R.drawable.msg_info,
                            failoverMsg != null ? failoverMsg
                                    : ("WARP: " + (error == null ? "туннель не запущен" : error)),
                            false);
                }
            }
            refreshSettings();
        });
    }

    private void stopSubscriptionTunnel(Context context) {
        subscription.stopForAlternativeRoute(context);
    }

    /** Android requires the one-time VPN consent dialog before a tunnel can come up. */
    private void prepareAndStartWarp() {
        final long token = waitingWarpConsent;
        if (!warpRequested(token)) {
            warpOperationsGate.finish(token);
            return;
        }
        if (getParentActivity() == null) {
            Context context = getContext();
            if (context != null) cancelWarp(context);
            else warpOperationsGate.cancel();
            return;
        }
        if (!allowExternalVpnReplaceForWarp && isAndroidVpnActive()) {
            Context context = getContext();
            if (context != null) cancelWarp(context);
            else warpOperationsGate.cancel();
            ColgramUiKit.showNotice(this, R.drawable.msg_info,
                    "Активен внешний VPN — запуск WARP отменён", false);
            return;
        }
        try {
            Intent prepare = android.net.VpnService.prepare(getParentActivity());
            if (prepare != null) startActivityForResult(prepare, REQ_WARP_VPN);
            else startWarpTunnel();
        } catch (Throwable failure) {
            Context context = getContext();
            if (context != null) completeWarpAttempt(token, context, failure.toString());
            else warpOperationsGate.finish(token);
        }
    }

    private void startWarpTunnel() {
        final Context context = getContext();
        final long token = waitingWarpConsent;
        final long routeEpoch = warpRouteEpoch;
        waitingWarpConsent = -1L;
        if (context == null || !warpRequested(token)) {
            warpOperationsGate.finish(token);
            return;
        }
        warpOperations.execute(() -> {
            if (!warpRequested(token)) {
                warpOperationsGate.finish(token);
                return;
            }
            boolean prevAutoProxy = ColgramConfig.isAutoProxyEnabled();
            boolean prevDcRemap = ColgramConfig.isDcRemapEnabled();
            boolean prevIpv6Bypass = ColgramConfig.isIpv6BypassEnabled();
            String error = null;
            try {
                ColgramConfig.setAutoProxyEnabled(false);
                ColgramSubscriptionControls.stopStoredProfile(context);
                org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(context);
                org.colgram.core.ColgramCallSocksTunnel.awaitStopped(context, 3000L);
                ColgramConfig.setDcRemapEnabled(false);
                ColgramConfig.setIpv6BypassEnabled(false);
                ColgramProxyManager.applyDcRemap(false);
                ColgramProxyManager.ProxyItem currentRoute = ColgramProxyManager.getCurrentActiveProxy();
                if (currentRoute != null && !currentRoute.isLocalDpi()) {
                    ColgramProxyManager.disableProxySync(context);
                    ColgramProxyManager.notifyProxySettingsChanged();
                }
                if (!warpRequested(token) || !ColgramRouteEpoch.isCurrent(routeEpoch)) {
                    warpOperationsGate.finish(token);
                    return;
                }
                org.colgram.core.ColgramWarpTunnel.bringUp(context.getApplicationContext(), routeEpoch, true);
            } catch (Throwable failure) {
                error = failure.getMessage() == null ? failure.toString() : failure.getMessage();
            }
            if (ColgramRouteEpoch.isCurrent(routeEpoch)
                    && (error != null || !org.colgram.core.ColgramWarpTunnel.isUp())) {
                if (prevAutoProxy) ColgramConfig.setAutoProxyEnabled(true);
                if (prevDcRemap) {
                    ColgramConfig.setDcRemapEnabled(true);
                    ColgramProxyManager.applyDcRemap(true);
                }
                if (prevIpv6Bypass) ColgramConfig.setIpv6BypassEnabled(true);
            }
            if (!warpRequested(token)) {
                warpOperationsGate.finish(token);
                return;
            }
            completeWarpAttempt(token, context, error);
        });
    }

    private String warpStatusLine() {
        if (!org.colgram.core.ColgramWarpTunnel.isBackendAvailable()) return "бэкенд недоступен";
        if (org.colgram.core.ColgramWarpTunnel.isReconnecting()) {
            String stage = org.colgram.core.ColgramWarpMasqueTunnel.startupStage();
            if (stage == null || stage.isEmpty()) stage = "Переподключение WARP…";
            return stage + " · нажмите для отмены";
        }
        if (warpOperationsGate.isPending()) {
            String stage = org.colgram.core.ColgramWarpMasqueTunnel.startupStage();
            if (stage == null) stage = waitingWarpConsent >= 0 ? "разрешение VPN" : "запуск";
            return stage + " · нажмите для отмены";
        }
        if (org.colgram.core.ColgramWarpTunnel.isFailoverBypassActive()) {
            String failover = org.colgram.core.ColgramWarpTunnel.failoverStatus();
            if (failover != null && !failover.isEmpty()) return failover;
        }
        String failure = org.colgram.core.ColgramWarpTunnel.lastFailureReason();
        if (failure != null && !failure.isEmpty()
                && !org.colgram.core.ColgramWarpTunnel.isUp()) {
            return "не работает: " + failure;
        }
        if (org.colgram.core.ColgramWarpTunnel.isUp()) {
            return (org.colgram.core.ColgramWarpTunnel.isConnected()
                    ? ColgramProxyManager.isTelegramConnected() ? "WARP подключён · Telegram доступен · "
                            : "WARP подключён · ожидаем связь с Telegram · " : "подключается · ")
                    + org.colgram.core.ColgramWarpTunnel.transportDescription();
        }
        if (org.colgram.core.ColgramWarp.isRegistered()) return "выключен · нажмите, чтобы включить";
        return "выключен · нажмите, чтобы подключить";
    }

    private String dpiStatusLine() {
        if (isAndroidVpnActive()) return "Внешний VPN активен · локальный обход на паузе";
        if (!ColgramDpiBypass.isBound()) return "локальный транспорт ещё не запущен";
        ColgramProxyManager.ProxyItem route = ColgramProxyManager.getCurrentActiveProxy();
        if (route == null || !route.isLocalDpi()) return "поверх локального слоя выбран другой транспорт";
        if (ColgramDpiBypass.isL3RelayCascadeActive() || ColgramDpiBypass.isStrictL3WhitelistDetected()) {
            return ColgramDpiBypass.upstreamStatus();
        }
        if (ColgramDpiBypass.bytesFromTarget() > 0 && ColgramProxyManager.isTelegramConnected()) return "подключён к Telegram";
        return ColgramDpiBypass.upstreamStatus();
    }

    private String subscriptionStatusLine() {
        return subscription.statusLine();
    }

    private String subscriptionTunnelStatus(Context context) {
        return context == null ? "stopped" : subscription.rawStatus();
    }

    private String systemDpiStatusLine() {
        Context ctx = getContext();
        String st = netStateSnapActive ? netStateSnapSysStatus
                : org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(ctx);
        boolean activeOrStopping = netStateSnapActive ? netStateSnapSysActiveOrStopping
                : (ctx != null && org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(ctx));
        if ("running".equals(st)) {
            return "Активен для всего телефона (SNI-разрез + DoH + QUIC-блок)";
        }
        if ("stopping".equals(st)) {
            return "Остановка системного обхода… · нажмите для сброса";
        }
        if ("starting".equals(st) || systemDpiPending) {
            return "Запуск системного локального обхода…";
        }
        if (activeOrStopping) {
            return "Системный VPN-туннель завис в фоне · нажмите для отключения";
        }
        if ("failed".equals(st)) {
            String err = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(ctx);
            return (err != null && !err.isEmpty())
                    ? ("Ошибка запуска (" + err + ") · нажмите для повтора")
                    : "Не удалось запустить · нажмите для повтора";
        }
        return "YouTube, Discord, браузеры и звонки · без внешнего VPN · для L3-блокировок (например, AnyDesk) доступен WARP";
    }

    private void toggleSystemDpiFromSettings() {
        Context ctx = getContext();
        Activity act = getParentActivity();
        if (ctx == null || act == null) return;
        Context app = ctx.getApplicationContext();
        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);
        boolean activeOrStopping = org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(app);
        if ("running".equals(st) || "starting".equals(st) || "stopping".equals(st)
                || activeOrStopping || systemDpiPending) {
            waitingSystemDpiConsent = false;
            systemDpiPending = false;
            ColgramRouteEpoch.next();
            final boolean needForce = "stopping".equals(st)
                    || (activeOrStopping && !"running".equals(st) && !"starting".equals(st));
            warpOperations.execute(() -> {
                if (needForce) {
                    org.colgram.core.ColgramCallSocksTunnel.forceStopSystemDpi(app);
                } else {
                    org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(app);
                }
                uiHandler.post(() -> {
                if (destroyed || isFinishing()) return;
                refreshSettings();
            });
            });
            refreshSettings();
            return;
        }
        if (!systemDpiExternalVpnConfirmed && isAndroidVpnActive()) {
            ColgramUiKit.showConfirmSheet(
                    act,
                    resourceProvider,
                    R.drawable.msg_info,
                    "Внешний VPN активен",
                    "Включение системного локального обхода займёт слот Android VPN и отключит текущий внешний VPN. Продолжить?",
                    "Заменить",
                    false,
                    () -> {
                        systemDpiExternalVpnConfirmed = true;
                        try {
                            toggleSystemDpiFromSettings();
                        } finally {
                            systemDpiExternalVpnConfirmed = false;
                        }
                    },
                    LocaleController.getString(R.string.Cancel),
                    null
            );
            return;
        }
        if (ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {
            cancelWarp(app);
        }
        stopSubscriptionTunnel(app);
        ColgramProxyManager.cancelProxySelection();
        try {
            Intent prepare = android.net.VpnService.prepare(act);
            if (prepare != null) {
                waitingSystemDpiConsent = true;
                systemDpiPending = true;
                startActivityForResult(prepare, REQ_SYSTEM_DPI_VPN);
                refreshSettings();
            } else {
                startSystemDpiFromSettings(app);
            }
        } catch (Throwable failure) {
            waitingSystemDpiConsent = false;
            systemDpiPending = false;
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Нет разрешения Android VPN", false);
            refreshSettings();
        }
    }

    private void startSystemDpiFromSettings(Context app) {
        systemDpiPending = true;
        ColgramRouteEpoch.next();
        refreshSettings();
        warpOperations.execute(() -> {
            String err = null;
            try {
                if (!org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 6000L)) {
                    err = "VPN_TEARDOWN_TIMEOUT";
                } else {
                    if (ColgramProxyManager.isExternalRemoteProxyActive()) {
                        ColgramProxyManager.disableProxySync(app);
                        ColgramProxyManager.notifyProxySettingsChanged();
                    }
                    org.colgram.core.ColgramCallSocksTunnel.startSystemDpi(app);
                    for (int i = 0; i < 80; i++) {
                        String curSt = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);
                        if (!"starting".equals(curSt)) {
                            if ("failed".equals(curSt) || !"running".equals(curSt)) {
                                String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);
                                err = (last != null && !last.isEmpty()) ? last : ("VPN_" + curSt);
                            }
                            break;
                        }
                        try { Thread.sleep(75L); } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if (err == null && "starting".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app))) {
                        String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);
                        if (last != null && !last.isEmpty()) {
                            err = last;
                        }
                    }
                }
            } catch (Throwable t) {
                String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);
                err = (last != null && !last.isEmpty()) ? last : t.getClass().getSimpleName();
            }
            final String finalErr = err;
            uiHandler.post(() -> {
                systemDpiPending = false;
                if (destroyed || isFinishing()) return;
                if (finalErr != null && getContext() != null) {
                    ColgramUiKit.showNotice(ColgramSettingsActivity.this, R.drawable.msg_info, "Локальный обход: " + finalErr, true);
                }
                refreshSettings();
            });
        });
    }

    private boolean isAndroidVpnActive() {
        Context context = getContext();
        if (context == null) return false;
        android.net.NetworkCapabilities caps = null;
        try {
            android.net.ConnectivityManager manager = context.getSystemService(android.net.ConnectivityManager.class);
            android.net.Network active = manager == null ? null : manager.getActiveNetwork();
            caps = active == null ? null : manager.getNetworkCapabilities(active);
        } catch (Throwable ignored) {
            return false;
        }
        if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
            return false;
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                int ownerUid = caps.getOwnerUid();
                if (ownerUid == android.os.Process.myUid()) {
                    return false;
                }
                if (ownerUid > 0) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        // ownerUid <= 0 (redacted on API 30+ or unavailable on API < 30):
        // treat as external unless Colgram's own VPN is actually live.
        if (ColgramDpiBypass.activeSystemDpiVpn() != null
                || org.colgram.core.ColgramWarpTunnel.isUp()
                || "running".equals(subscriptionTunnelStatus(context))) {
            return false;
        }
        return true;
    }

    /**
     * Enter or clear the relay that carries WARP where Cloudflare's UDP is dropped.
     *
     * Four fields, because that is what a WireGuard peer actually needs: the relay terminates
     * the handshake, so it has its own public key and it needs the peer's preshared key. The
     * row reports it afterwards, so a relay that is entered but not working is visible as a relay
     * rather than as WARP quietly failing.
     */
    private void showWarpRelayDialog() {
        Activity act = getParentActivity();
        if (act == null) return;
        LinearLayout layout = new LinearLayout(act);
        layout.setOrientation(LinearLayout.VERTICAL);

        android.widget.EditText address = relayField(layout, "Адрес релея",
                org.colgram.core.ColgramWarp.relayAddress());
        android.widget.EditText port = relayField(layout, "Порт",
                org.colgram.core.ColgramWarp.relayPort() > 0
                        ? String.valueOf(org.colgram.core.ColgramWarp.relayPort()) : "");
        android.widget.EditText publicKey = relayField(layout, "Публичный ключ релея",
                org.colgram.core.ColgramWarp.relayPublicKey());
        android.widget.EditText preshared = relayField(layout, "Preshared key (если есть)",
                org.colgram.core.ColgramWarp.relayPresharedKey());

        ColgramUiKit.showCustomViewSheet(
                act,
                resourceProvider,
                R.drawable.msg_link2,
                "Релей для WARP",
                "Нужен, если UDP Cloudflare заблокирован: релея держите сами, он принимает WireGuard по UDP и проксирует в Cloudflare. Запускайте его с ключом --udp-listen: порт отсюда должен быть UDP, иначе туннель не поднимется.",
                layout,
                "Сохранить",
                s -> {
                    int portNumber = 0;
                    try {
                        portNumber = Integer.parseInt(port.getText().toString().trim());
                    } catch (Exception ignored) {
                    }
                    org.colgram.core.ColgramWarp.setRelay(address.getText().toString(), portNumber,
                            publicKey.getText().toString(), preshared.getText().toString());
                    if (cloudflareWarpRow >= 0) safeNotifyItemChanged(cloudflareWarpRow);
                    ColgramUiKit.showNotice(this, R.drawable.msg_link2,
                            org.colgram.core.ColgramWarp.hasRelay() ? "Релей сохранён" : "Релей очищен", false);
                    return true;
                },
                null,
                null,
                LocaleController.getString(R.string.Cancel),
                true,
                false
        );
    }

    private android.widget.EditText relayField(LinearLayout layout, String hint, String value) {
        Activity act = getParentActivity();
        Context ctx = act != null ? act : getContext();
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        EditTextBoldCursor input = ColgramUiKit.makeStyledEditText(
                ctx, resourceProvider, pal, hint, value, android.text.InputType.TYPE_CLASS_TEXT, true);
        LinearLayout box = ColgramUiKit.makeInputContainer(ctx, pal, input, false);
        layout.addView(box, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        ((LinearLayout.LayoutParams) box.getLayoutParams()).bottomMargin = AndroidUtilities.dp(8);
        return input;
    }

    private void showAntiDeleteMaxMediaSelector() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final int[] presets = {20, 50, 100, 0};
        final int cur = ColgramConfig.getAntiDeleteMaxMediaMb();
        java.util.List<ColgramUiKit.ChoiceItem> items = new java.util.ArrayList<>(presets.length);
        items.add(new ColgramUiKit.ChoiceItem("20 МБ", "Экономичный лимит автосохранения медиа", R.drawable.msg_media, 0, cur == 20, false, null));
        items.add(new ColgramUiKit.ChoiceItem("50 МБ", "Оптимальный баланс для фото и коротких видео", R.drawable.msg_media, 0, cur == 50, false, null));
        items.add(new ColgramUiKit.ChoiceItem("100 МБ", "Расширенный лимит для тяжёлых видео и файлов", R.drawable.msg_media, 0, cur == 100, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Без лимита", "Автосохранять медиа анти-удаления любого размера", R.drawable.msg_speed, 0, cur == 0, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_media,
                "Лимит медиа для анти-удаления",
                "Максимальный размер одного файла, который автоматически сохраняется и защищается от очистки при анти-удалении.",
                items,
                idx -> {
                    if (idx < 0 || idx >= presets.length) return;
                    ColgramConfig.setAntiDeleteMaxMediaMb(presets[idx]);
                    if (antiDeleteMaxMediaRow >= 0) {
                        safeNotifyItemChanged(antiDeleteMaxMediaRow);
                    }
                }
        );
    }

    private static String formatAntiDeleteMaxMediaLabel(int mb) {
        return mb <= 0 ? "Без лимита" : (mb + " МБ");
    }

    private void showStorageCapSelector() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        int[] basePresets = org.colgram.core.ColgramInfiniteStorage.CAP_PRESETS_MB;
        boolean hasZero = false;
        for (int v : basePresets) {
            if (v == 0) { hasZero = true; break; }
        }
        final int[] caps = hasZero ? basePresets.clone() : java.util.Arrays.copyOf(basePresets, basePresets.length + 1);
        if (!hasZero) caps[caps.length - 1] = 0;
        boolean finite = ColgramShieldConfig.isStorageCapEnabled() && !ColgramConfig.isUnlimitedMemoryEnabled();
        int curCap = finite ? ColgramShieldConfig.getStorageHardCapMb() : 0;
        java.util.List<ColgramUiKit.ChoiceItem> items = new java.util.ArrayList<>(caps.length);
        for (int capMb : caps) {
            if (capMb == 0) {
                items.add(new ColgramUiKit.ChoiceItem("Без лимита", "Отключает жёсткую квоту хранилища", R.drawable.msg_speed, 0, !finite, false, null));
            } else if (capMb == 128) {
                items.add(new ColgramUiKit.ChoiceItem("128 МБ (Ультра-экономия)", "Минимальный кэш · мгновенная авто-очистка", R.drawable.msg_clearcache, 0, finite && curCap == 128, false, null));
            } else if (capMb == 256) {
                items.add(new ColgramUiKit.ChoiceItem("256 МБ", "Жёсткий минимум на диске", R.drawable.msg_clearcache, 0, finite && curCap == 256, false, null));
            } else if (capMb == 512) {
                items.add(new ColgramUiKit.ChoiceItem("512 МБ", "Компактный сингулярный кэш · до 512 МБ локально", R.drawable.msg_folders, 0, finite && curCap == 512, false, null));
            } else if (capMb == 1024) {
                items.add(new ColgramUiKit.ChoiceItem("1 ГБ (1024 МБ)", "Сбалансированный локальный кэш", R.drawable.msg_folders, 0, finite && curCap == 1024, false, null));
            } else if (capMb == 1536) {
                items.add(new ColgramUiKit.ChoiceItem("1.5 ГБ (1536 МБ · Рекомендуется)", "По умолчанию · оптимальный баланс скорости и места", R.drawable.outline_shield_check, 0, finite && curCap == 1536, false, null));
            } else if (capMb == 2048) {
                items.add(new ColgramUiKit.ChoiceItem("2 ГБ (2048 МБ)", "Повышенный локальный предел", R.drawable.msg_folders, 0, finite && curCap == 2048, false, null));
            } else {
                items.add(new ColgramUiKit.ChoiceItem(capMb + " МБ", "Локальный предел кэша", R.drawable.msg_folders, 0, finite && curCap == capMb, false, null));
            }
        }
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_clearcache,
                "Лимит локального кэша",
                "Медиа всегда остаются в облаке Telegram; на устройстве хранится только кэш в пределах выбранного лимита. Удалённые сообщения защищены от очистки.",
                items,
                idx -> {
                    if (idx < 0 || idx >= caps.length) return;
                    org.colgram.core.ColgramUnlimitedMemory.applyStorageCap(act, caps[idx]);
                    if (caps[idx] > 0) {
                        org.colgram.core.ColgramInfiniteStorage.setLocalCacheCapMb(act, caps[idx]);
                        org.colgram.core.ColgramInfiniteStorage.setEnabled(act, true);
                    } else {
                        org.colgram.core.ColgramInfiniteStorage.setEnabled(act, false);
                    }
                    if (storageCapRow >= 0) safeNotifyItemChanged(storageCapRow);
                    if (infiniteStorageRow >= 0) safeNotifyItemChanged(infiniteStorageRow);
                    if (infiniteStorageTrimNowRow >= 0) safeNotifyItemChanged(infiniteStorageTrimNowRow);
                }
        );
    }

    private String getCategoryTitle() {
        switch (category) {
            case CATEGORY_NETWORK: return "Обход и сеть";
            case CATEGORY_PRIVACY: return "Приватность и антиудаление";
            case CATEGORY_CHATS: return "Чаты и сообщения";
            case CATEGORY_NEWS: return "Новости и лента";
            case CATEGORY_APPEARANCE: return "Интерфейс и внешний вид";
            case CATEGORY_TOOLS: return "Фейк-чаты и инструменты";
            case CATEGORY_BROADCAST: return "Рассылка и автоматизация";
            case CATEGORY_GUIDES: return "Гайды и обучение";
            case CATEGORY_ABOUT: return "О Colgram";
            case CATEGORY_HUB:
            default:
                return "Настройки Colgram";
        }
    }

    private String getCategoryGuideId() {
        switch (category) {
            case CATEGORY_NETWORK: return ColgramGuideSheet.GUIDE_VPN;
            case CATEGORY_PRIVACY: return ColgramGuideSheet.GUIDE_PRIVACY;
            case CATEGORY_CHATS: return ColgramGuideSheet.GUIDE_CHATS_FILTERS;
            case CATEGORY_NEWS: return ColgramGuideSheet.GUIDE_NEWS;
            case CATEGORY_APPEARANCE: return ColgramGuideSheet.GUIDE_DESIGN_BARS;
            case CATEGORY_TOOLS: return ColgramGuideSheet.GUIDE_BATTERY_BACKUP;
            case CATEGORY_BROADCAST: return ColgramGuideSheet.GUIDE_COLEMAILER;
            case CATEGORY_ABOUT: return ColgramGuideSheet.GUIDE_UPDATES;
            case CATEGORY_HUB:
            case CATEGORY_GUIDES:
            default:
                return null;
        }
    }

    private String getCategoryGuideLabel() {
        switch (category) {
            case CATEGORY_NETWORK: return "Как работает обход и сеть?";
            case CATEGORY_PRIVACY: return "Как настроить невидимку и антиудаление?";
            case CATEGORY_CHATS: return "Гайд: антипинг, антиреакции и реклама";
            case CATEGORY_NEWS: return "Как работают Новости как в Premium?";
            case CATEGORY_APPEARANCE: return "Гайд: цвет выделения и внешний вид";
            case CATEGORY_TOOLS: return "Гайд: хранилище, файлы, батарея и бэкап";
            case CATEGORY_BROADCAST: return "Как настроить рассылку по шагам?";
            case CATEGORY_ABOUT: return "Как работают версии и обновления?";
            default: return "Интерактивный гайд по разделу";
        }
    }

    private String getCategoryKolitiTip() {
        switch (category) {
            case CATEGORY_NETWORK:
                return "Локальный обход DPI работает сразу для Telegram. Нужен обход YouTube и браузера — включите системный режим или WARP.";
            case CATEGORY_PRIVACY:
                return "Режим призрака и Анти-удаление работают локально: читайте незаметно и сохраняйте удалённые сообщения.";
            case CATEGORY_CHATS:
                return "Отключите спам-пинги, рекламу и лишние реакции — Колити-учитель покажет, как всё настроить за 30 секунд.";
            case CATEGORY_NEWS:
                return "Переключайте «Для Вас» и «Добавлены», компактный дайджест и автоперевод иностранных постов в 1 тап.";
            case CATEGORY_APPEARANCE:
                return "Настройте акцент темы, нижнюю панель, локальный профиль и бесплатный Colgram Premium без синих артефактов.";
            case CATEGORY_BROADCAST:
                return "Рассылки можно ставить на паузу в 1 тап без удаления — настройки и чаты полностью сохраняются.";
            case CATEGORY_TOOLS:
                return "Ограничьте локальный кэш, тестируйте Фейк-чаты с Premium-эмодзи и делайте бэкап настроек в 1 файл.";
            case CATEGORY_ABOUT:
                return "Проверяйте свежие сборки Colgram в «Версии и обновления» — загрузка идёт в 4 потока с проверкой SHA-256.";
            case CATEGORY_HUB:
            default:
                return "Колити-учитель в академической шапке с указкой пошагово покажет обход, Premium, рассылки, Фейк-чат и новости!";
        }
    }

    private String buildHubNetworkSummary(Context ctx) {
        boolean sysWide = ctx != null && (systemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(ctx));
        boolean warp = ColgramConfig.isWarpEnabled() && org.colgram.core.ColgramWarpTunnel.isConnected();
        boolean extVpn = isAndroidVpnActive() || "running".equals(subscriptionTunnelStatus(ctx));
        ColgramProxyManager.ProxyItem activeRoute = ColgramProxyManager.getCurrentActiveProxy();
        boolean userProxy = ctx != null && ColgramProxyManager.isProxyEnabled(ctx) && activeRoute != null && !activeRoute.isLocalDpi();
        String status = ColgramDpiBypass.unifiedUserStatus(sysWide, extVpn, warp, userProxy);
        String saver = org.colgram.core.ColgramTrafficSaver.isEnabled(ctx)
                ? (" · " + org.colgram.core.ColgramTrafficSaver.getModeLabel(ctx))
                : "";
        return status + saver + " · VPN, ускорение медиа и экономия трафика";
    }

    private String buildHubPrivacySummary() {
        int active = 0;
        if (ColgramConfig.isGhostReadEnabled()) active++;
        if (ColgramConfig.isGhostTypingEnabled()) active++;
        if (ColgramConfig.isGhostOnlineEnabled()) active++;
        if (ColgramConfig.isAntiDeleteEnabled()) active++;
        return (ColgramConfig.isAntiDeleteEnabled() ? "Антиудаление ВКЛ" : "Антиудаление ВЫКЛ")
                + " · невидимка (" + active + "/4), история правок, маскировка";
    }

    private String buildHubChatsSummary() {
        return (ColgramPremiumConfig.isBlockSponsoredAdsEnabled() ? "0 рекламы" : "Реклама не скрыта")
                + " · " + (ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled() ? "Анти-пинг ВКЛ" : "Анти-пинг")
                + " · " + ColgramAntiReactionsHelper.getSettingsSummary(currentAccount);
    }

    private String buildHubNewsSummary(Context ctx) {
        String tab = org.colgram.core.ColgramNewsConfig.getDefaultTab(ctx) == org.colgram.core.ColgramNewsConfig.TAB_ADDED
                ? "«Добавлены»" : "«Для Вас»";
        String mode = org.colgram.core.ColgramNewsConfig.isCompactMode(ctx) ? "Дайджест" : "Полный";
        String tr = org.colgram.core.ColgramNewsConfig.isAutoTranslateEnabled(ctx) ? " · Перевод ВКЛ" : "";
        return tab + " · " + mode + tr;
    }

    private String buildHubAppearanceSummary() {
        String selMode = org.colgram.core.ColgramDesignConfig.getSelectionCircleModeLabel(
                org.colgram.core.ColgramDesignConfig.getSelectionCircleMode());
        String fx = org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled() ? "Эффекты ВКЛ" : "Эконом-UI";
        return "Выделение: " + selMode + " · " + fx + " · темы и нижняя панель";
    }

    private String buildHubToolsSummary(Context ctx) {
        int fakeCount = org.colgram.core.ColgramFakeChatStore.getThreadCount(ctx, currentAccount);
        String cap = ColgramShieldConfig.isStorageCapEnabled()
                ? (ColgramShieldConfig.getStorageHardCapMb() + " МБ") : "без лимита";
        return "Фейк-чатов: " + fakeCount + " · кэш " + cap + " · файлы, сейф, плагины, бэкап";
    }

    private String buildHubBroadcastSummary() {
        return "Colemailer, !инструкция (" + (ColgramConfig.isColemailerCommandsEnabled() ? "ВКЛ" : "ВЫКЛ")
                + "), автоответчик (" + (ColgramConfig.isAutoReplyEnabled() ? "ВКЛ" : "ВЫКЛ") + ")";
    }

    private String buildHubGuidesSummary(Context ctx) {
        java.util.List<ColgramGuideSheet.GuideSpec> all = ColgramGuideSheet.getAllGuides();
        int seen = 0;
        for (int i = 0; i < all.size(); i++) {
            if (ColgramGuideSheet.hasSeenGuide(ctx, all.get(i).id)) seen++;
        }
        return "Пройдено " + seen + " из " + all.size() + " · анимированные гайды и подсветка";
    }

    private void showSelectionCircleModePicker() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        int cur = org.colgram.core.ColgramDesignConfig.getSelectionCircleMode();
        java.util.List<ColgramUiKit.ChoiceItem> items = new java.util.ArrayList<>(6);
        items.add(new ColgramUiKit.ChoiceItem("Акцент темы (Рекомендуется)", "Всегда повторяет цвет вашей темы Telegram — никогда не зелёный", R.drawable.msg_theme, 0, cur == org.colgram.core.ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Синий Telegram", "Классический фирменный синий кружок (#229AF0 / #52A8FF)", R.drawable.msg_check_s, 0, cur == org.colgram.core.ColgramDesignConfig.SELECTION_CIRCLE_TELEGRAM_BLUE, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Фиолетовый", "Глубокий фиолетовый акцент выделения", R.drawable.msg_palette, 0, cur == org.colgram.core.ColgramDesignConfig.SELECTION_CIRCLE_VIOLET, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Малиновый", "Яркий алый акцент в стиле Colgram", R.drawable.msg_palette, 0, cur == org.colgram.core.ColgramDesignConfig.SELECTION_CIRCLE_CRIMSON, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Бирюзовый", "Чистый неоново-бирюзовый акцент", R.drawable.msg_palette, 0, cur == org.colgram.core.ColgramDesignConfig.SELECTION_CIRCLE_CYAN, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Янтарный", "Тёплый золотисто-янтарный акцент", R.drawable.msg_palette, 0, cur == org.colgram.core.ColgramDesignConfig.SELECTION_CIRCLE_AMBER, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_select,
                "Цвет кружка выделения сообщений",
                "Применяется мгновенно во всех чатах, диалогах и медиа — в светлой, тёмной и Cyber-теме.",
                items,
                idx -> {
                    if (idx < 0 || idx > org.colgram.core.ColgramDesignConfig.SELECTION_CIRCLE_AMBER) return;
                    org.colgram.core.ColgramDesignConfig.setSelectionCircleMode(idx);
                    try {
                        Theme.ThemeInfo curTheme = Theme.getCurrentTheme();
                        if (curTheme != null) {
                            LaunchActivity.colgramSyncAllPanesAfterTheme(curTheme, false);
                        }
                    } catch (Throwable ignored) {}
                    if (selectionCircleModeRow >= 0) {
                        safeNotifyItemChanged(selectionCircleModeRow);
                    }
                    ColgramUiKit.showNotice(this, R.drawable.msg_check_s,
                            "Цвет выделения: " + org.colgram.core.ColgramDesignConfig.getSelectionCircleModeLabel(idx),
                            false);
                }
        );
    }

    private void showNewsDefaultTabPicker() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        int cur = org.colgram.core.ColgramNewsConfig.getDefaultTab(act);
        java.util.List<ColgramUiKit.ChoiceItem> items = new java.util.ArrayList<>(2);
        items.add(new ColgramUiKit.ChoiceItem("Для Вас", "Общая лента последних публикаций из всех ваших каналов", R.drawable.msg_channel, 0, cur == org.colgram.core.ColgramNewsConfig.TAB_FOR_YOU, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Добавлены", "Только выбранные вами приоритетные каналы", R.drawable.msg_check_s, 0, cur == org.colgram.core.ColgramNewsConfig.TAB_ADDED, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_channel,
                "Вкладка «Новости» по умолчанию",
                "Выберите, какую вкладку открывать первой при переходе в «Новости».",
                items,
                idx -> {
                    int nextTab = idx == 1 ? org.colgram.core.ColgramNewsConfig.TAB_ADDED : org.colgram.core.ColgramNewsConfig.TAB_FOR_YOU;
                    org.colgram.core.ColgramNewsConfig.setDefaultTab(act, nextTab);
                    if (newsDefaultTabRow >= 0) {
                        safeNotifyItemChanged(newsDefaultTabRow);
                    }
                }
        );
    }

    private void showTrafficSaverModePicker() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        int cur = org.colgram.core.ColgramTrafficSaver.getMode(act);
        java.util.List<ColgramUiKit.ChoiceItem> items = new java.util.ArrayList<>(4);
        items.add(new ColgramUiKit.ChoiceItem("Выключено", "Стандартный расход батареи и трафика Telegram", R.drawable.msg_speed, 0, cur == org.colgram.core.ColgramTrafficSaver.MODE_OFF, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Умная экономия (Рекомендуется)", "Бережёт батарею, снижает нагрев и режет фоновые истории/видео; видимые фото и Новости мгновенно", R.drawable.outline_shield_check, 0, cur == org.colgram.core.ColgramTrafficSaver.MODE_SMART, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Ультра-экономия", "Максимальная экономия батареи, нагрева и трафика на мобильной сети", R.drawable.settings_data, 0, cur == org.colgram.core.ColgramTrafficSaver.MODE_ULTRA, false, null));
        items.add(new ColgramUiKit.ChoiceItem("Сбросить счётчик экономии", org.colgram.core.ColgramTrafficSaver.formatSavedSummary(act), R.drawable.msg_reset, 0, false, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.settings_data,
                "Умная экономия батареи и трафика",
                "Единый режим бережёт заряд, охлаждает телефон и режет лишние фоновые загрузки. При включённом пункте «Сохранять медиа для антиудаления» фото/кружки/голосовые в ЛС сохраняются.",
                items,
                idx -> {
                    if (idx == 3) {
                        org.colgram.core.ColgramTrafficSaver.resetStats(act);
                        ColgramUiKit.showNotice(this, R.drawable.msg_reset, "Счётчик сэкономленного трафика сброшен", false);
                    } else if (idx >= 0 && idx <= 2) {
                        org.colgram.core.ColgramTrafficSaver.setMode(act, idx);
                        org.colgram.core.ColgramOptimizer.setEcoMode(act, idx);
                    }
                    if (heroBannerRow >= 0) safeNotifyItemChanged(heroBannerRow);
                    if (liveTelemetryRow >= 0) safeNotifyItemChanged(liveTelemetryRow);
                    if (trafficSaverModeRow >= 0) safeNotifyItemChanged(trafficSaverModeRow);
                    if (trafficSaverAntiDeleteRow >= 0) safeNotifyItemChanged(trafficSaverAntiDeleteRow);
                }
        );
    }

    private void showCloudVaultSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final Context appCtx = act.getApplicationContext();
        boolean autoEvict = org.colgram.core.ColgramCloudVault.isAutoEvictAfterUpload(appCtx);
        java.util.List<ColgramUiKit.ChoiceItem> items = new java.util.ArrayList<>(4);
        items.add(new ColgramUiKit.ChoiceItem(
                autoEvict ? "Авто-очистка после выгрузки: ВКЛ" : "Авто-очистка после выгрузки: ВЫКЛ",
                "Удалять локальную копию только ПОСЛЕ подтверждения сервером Telegram",
                R.drawable.msg_clearcache, 0, autoEvict, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Освободить подтверждённые локальные копии",
                "Очистка выполняется в фоне · только файлы с подтверждённым облачным msgId",
                R.drawable.msg_folders, 0, false, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Резервное копирование Anti-Delete",
                "Локальные копии остаются на месте — открыть «Избранное» для проверки облачного архива",
                R.drawable.outline_shield_check, 0, false, false, null));
        items.add(new ColgramUiKit.ChoiceItem(
                "Открыть «Избранное» (Облачное хранилище)",
                "Перейти в ваш личный облачный архив Telegram",
                R.drawable.msg_saved, 0, false, false, null));
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_folders,
                "Бесконечное облако (Cloud Vault)",
                org.colgram.core.ColgramCloudVault.formatSummary(appCtx) + "\n"
                        + org.colgram.core.ColgramInfiniteStorage.formatCloudVaultSubtitle(appCtx)
                        + "\nУдаление локальной копии происходит строго после ACK сервера.",
                items,
                idx -> {
                    if (idx == 0) {
                        boolean next = !org.colgram.core.ColgramCloudVault.isAutoEvictAfterUpload(appCtx);
                        org.colgram.core.ColgramCloudVault.setAutoEvictAfterUpload(appCtx, next);
                        if (cloudVaultRow >= 0) safeNotifyItemChanged(cloudVaultRow);
                        ColgramUiKit.showNotice(this, R.drawable.msg_folders,
                                next ? "Авто-очистка локальных копий после выгрузки ВКЛ" : "Авто-очистка локальных копий ВЫКЛ",
                                false);
                    } else if (idx == 1) {
                        ColgramUiKit.showNotice(this, R.drawable.msg_folders, "Освобождаю подтверждённые локальные копии в фоне…", false);
                        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                            long freed = org.colgram.core.ColgramCloudVault.evictAllUploadedLocalCopies(appCtx);
                            AndroidUtilities.runOnUIThread(() -> {
                                if (destroyed || isFinishing()) return;
                                if (cloudVaultRow >= 0) safeNotifyItemChanged(cloudVaultRow);
                                ColgramUiKit.showNotice(ColgramSettingsActivity.this, R.drawable.msg_check_s,
                                        "Освобождено " + org.colgram.core.ColgramTrafficSaver.formatBytes(freed) + " на устройстве",
                                        false);
                            });
                        });
                    } else if (idx == 2) {
                        int pinnedCount = org.colgram.core.ColgramInfiniteStorage.getPinnedAntiDeleteCount(appCtx);
                        ColgramUiKit.showNotice(this, R.drawable.outline_shield_check,
                                "Защищённых медиа Anti-Delete: " + pinnedCount + " · сохраняются локально без автоудаления",
                                false);
                        long selfId = getUserConfig().getClientUserId();
                        if (selfId != 0L) {
                            android.os.Bundle args = new android.os.Bundle();
                            args.putLong("user_id", selfId);
                            presentFragment(new ChatActivity(args));
                        }
                    } else if (idx == 3) {
                        long selfId = getUserConfig().getClientUserId();
                        if (selfId != 0L) {
                            android.os.Bundle args = new android.os.Bundle();
                            args.putLong("user_id", selfId);
                            presentFragment(new ChatActivity(args));
                        }
                    }
                }
        );
    }

    private void showChangelogSheet() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        java.util.List<ColgramGuideSheet.GuideSpec> allGuides = ColgramGuideSheet.getAllGuides();
        int guideCount = allGuides.size();
        int totalSteps = 0;
        for (int i = 0; i < guideCount; i++) {
            totalSteps += allGuides.get(i).steps.size();
        }
        String changelog =
                "• Установлена сборка Colgram v" + org.telegram.messenger.BuildVars.BUILD_VERSION_STRING + "\n"
                + "• 9 разделов настроек с живыми индикаторами сети и обхода\n"
                + "• Интерактивные инструкции («Гид от Колити»): " + guideCount + " гайдов, " + totalSteps + " шагов\n"
                + "• Подробный список изменений для каждого релиза доступен в разделе «Версии и обновления»";
        ColgramUiKit.showInfoSheet(
                act,
                resourceProvider,
                R.drawable.msg_info,
                "Что нового в Colgram v" + org.telegram.messenger.BuildVars.BUILD_VERSION_STRING,
                changelog,
                "Понятно",
                null,
                null,
                null,
                true
        );
    }

    private void exportDiagnosticsReport() {
        Context ctx = getContext();
        if (ctx == null) return;
        String report = "Colgram Diagnostics (no PII)\n"
                + "Build: " + org.telegram.messenger.BuildVars.BUILD_VERSION_STRING
                + " (" + (ColgramBuildFlags.KOLITI_ENABLED ? "Koliti" : "Standard") + ")\n"
                + "Android: API " + android.os.Build.VERSION.SDK_INT + "\n"
                + "Bypass: " + buildHubNetworkSummary(ctx) + "\n"
                + "Selection Circle: " + org.colgram.core.ColgramDesignConfig.getSelectionCircleModeLabel(
                        org.colgram.core.ColgramDesignConfig.getSelectionCircleMode()) + "\n"
                + "Theme Dark: " + Theme.isCurrentThemeDark() + ", Cyber: " + ColgramConfig.isCyberThemeEnabled() + "\n"
                + "Anti-Delete: " + ColgramConfig.isAntiDeleteEnabled()
                + ", PreserveMedia: " + ColgramConfig.isPreserveMediaEnabled() + "\n"
                + "AdBlock: " + ColgramPremiumConfig.isBlockSponsoredAdsEnabled()
                + ", TrafficSaver: " + org.colgram.core.ColgramTrafficSaver.formatSavedSummary(ctx) + "\n"
                + "InfiniteStorage: " + org.colgram.core.ColgramInfiniteStorage.formatSettingsSubtitle(ctx) + "\n"
                + "Power Save Mode: " + org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ctx);
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Colgram Diagnostics", report));
            }
        } catch (Throwable ignored) {}
        Activity act = getParentActivity();
        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
            ColgramUiKit.showInfoSheet(
                    act, resourceProvider, R.drawable.msg_copy,
                    "Диагностика скопирована",
                    report,
                    "Готово", null, null, null, true
            );
        } else {
            ColgramUiKit.showNotice(this, R.drawable.msg_copy, "Отчёт диагностики скопирован в буфер обмена", false);
        }
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        public ListAdapter(Context context) {
            mContext = context;
        }

        @Override
        public int getItemCount() {
            return rowCount;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int position = holder.getAdapterPosition();
            return position == cloakEnabledRow || position == cloakModelRow || position == sessionHygieneRow ||
                   position == antiDeleteRow || position == antiDeleteSelfRow || position == antiDeleteHighlightRow || position == antiDeleteWipeRow || position == preserveMediaRow || position == antiDeleteMaxMediaRow || position == antiDeleteGroupsChannelsMediaRow || position == autoPinNeverExpireRow || position == editHistoryRow || position == autoHidePhoneRow || position == saveOneTimeMediaRow || position == hideScreenshotNotifyRow || position == forwardNoQuoteRow || position == showMessageSecondsRow || position == showMessageIdRow ||
                   position == quickBarRow || position == bottomBarRow || position == colgramNotificationsRow || position == antiReactionsRow || position == maxAnonymityRow || position == ghostReadRow || position == ghostAutoFlushRow || position == ghostTypingRow || position == ghostOnlineRow || position == alwaysOnlineRow || position == observedLastSeenRow || position == presenceWatchlistRow || position == stealthStoriesRow || position == hidePhoneLocalRow || position == contactSyncOptInRow || position == bypassFlagSecureRow || position == confirmCallsRow || position == confirmStickersRow || position == confirmLinksRow ||
                   position == dohRow || position == builtinProxyRow || position == proxyBrowserRow || position == currentProxyRow || position == ipv6BypassRow || position == dcRemapRow || position == excludeStockTgFromVpnRow || position == filterOtherTgAppsRow ||
                   position == ownProxyRow || position == proxyStatusRow || position == relayUrlRow || position == autoProxyRow ||
                   position == sandboxStorageRow || position == accountVaultRow || position == accountExportImportRow || position == liveWallpaperRow || position == menuEffectsRow || position == alwaysBackgroundRow || position == pinnedBgNotificationRow || position == batteryAutostartRow || position == batteryExemptionStatusRow || position == settingsBackupRow ||
                   position == defenderRow || position == botRealtimeRow || position == botTestRow || position == postButtonsRow || position == pluginsRow ||
                   position == antiSpamRow || position == colemailerBroadcastRow || position == colemailerCommandsRow || position == autoReplyRow || position == tempMailRow || position == versionsRow ||
                   position == cloudflareWarpRow || position == subscriptionRow || position == directConnectionRow
                   || position == publicProxyRow || position == subscriptionNodeRow || position == callsRow || position == browserRow
                   || position == dataSettingsRow || position == cacheSettingsRow
                   || position == premiumRow || position == localProfileRow || position == fakeChatToggleRow || position == fakeChatListRow || position == filesHubRow
                   || position == guidesHubRow || position == designStudioRow
                   || position == privacyAdvancedToggleRow || position == networkAdvancedToggleRow
                   || position == storageAdvancedToggleRow || position == toolsAdvancedToggleRow
                   || position == infiniteStorageRow || position == storageCapRow
                   || position == lazyShadowVaultRow || position == malwareShieldRow
                   || position == spamGuardMasterRow || position == antiPingBigGroupsRow || position == collapseSpamPingsRow
                   || position == autoClearMentionsRow || position == systemDpiRow
                   || position == catNetworkRow || position == catPrivacyRow || position == catChatsRow
                   || position == catNewsRow || position == catAppearanceRow || position == catToolsRow
                   || position == catBroadcastRow || position == catGuidesRow || position == catAboutRow
                   || position == downloadKolitiRow
                   || position == categoryGuideRow || position == adBlockRow || position == bypassNoForwardsRow
                   || position == selectionCircleModeRow || position == cleanTelegramPresetRow || position == downloadSpeedBoostRow
                   || position == trafficSaverModeRow || position == trafficSaverAntiDeleteRow
                   || position == infiniteStorageTrimNowRow || position == cloudVaultRow
                   || position == fakeChatStealthRow || position == fakeChatSoundsRow || position == fakeChatWallpaperRow
                   || position == newsOpenFeedRow || position == newsTabToggleRow || position == newsDefaultTabRow
                   || position == newsCompactModeRow || position == newsAutoTranslateRow || position == newsChannelStripRow
                   || position == newsRefreshCacheRow || position == newsHiddenChannelsRow || position == newsClearBookmarksRow
                   || position == guidesResetRow || position == aboutChangelogRow || position == aboutDiagnosticsRow
                   || (guidesListStartRow >= 0 && position >= guidesListStartRow && position < guidesListEndRow)
                   || position == dpiBypassRow;
        }

        @Override
        public int getItemViewType(int position) {
            if (position == heroBannerRow) return 5;
            if (position == liveTelemetryRow) return 6;
            if (position == kolitiTipRow) return 8;
            if (position == dpiBypassRow) return 4; // Clickable TextInfoPrivacyCell (recheckBypassListener), never a switch.
            if (position == vaultHeaderRow ||
                position == chatUiHeaderRow || position == hubCategoriesHeaderRow ||
                position == newsHeaderRow || position == appearanceHeaderRow || position == broadcastHeaderRow ||
                position == guidesHeaderRow || position == aboutHeaderRow ||
                position == networkHeaderRow || position == resourceHeaderRow || position == sandboxHeaderRow ||
                position == botsHeaderRow) {
                return 0; // HeaderCell
            } else if (position == cloakModelRow || position == sessionHygieneRow || position == currentProxyRow
                    || position == ownProxyRow || position == proxyStatusRow || position == relayUrlRow
                    || position == defenderRow || position == cacheSettingsRow
                    || position == directConnectionRow || position == publicProxyRow || position == cloudflareWarpRow
                    || position == subscriptionRow || position == subscriptionNodeRow
                    || position == callsRow || position == browserRow
                    || position == bottomBarRow || position == colgramNotificationsRow || position == antiReactionsRow || position == premiumRow || position == localProfileRow || position == fakeChatListRow || position == filesHubRow || position == storageCapRow
                    || position == guidesHubRow || position == designStudioRow
                    || position == privacyAdvancedToggleRow || position == networkAdvancedToggleRow
                    || position == storageAdvancedToggleRow || position == toolsAdvancedToggleRow
                    || position == liveWallpaperRow || position == settingsBackupRow || position == pluginsRow
                    || position == autoReplyRow || position == botTestRow || position == dataSettingsRow
                    || position == catNetworkRow || position == catPrivacyRow || position == catChatsRow
                    || position == catNewsRow || position == catAppearanceRow || position == catToolsRow
                    || position == catBroadcastRow || position == catGuidesRow || position == catAboutRow
                    || position == downloadKolitiRow
                    || position == categoryGuideRow || position == selectionCircleModeRow || position == cleanTelegramPresetRow
                    || position == trafficSaverModeRow || position == infiniteStorageTrimNowRow || position == cloudVaultRow
                    || position == newsOpenFeedRow || position == newsDefaultTabRow || position == newsRefreshCacheRow || position == newsHiddenChannelsRow || position == newsClearBookmarksRow
                    || position == antiDeleteMaxMediaRow || position == batteryExemptionStatusRow
                    || position == guidesResetRow || position == aboutVersionRow || position == aboutChangelogRow || position == aboutDiagnosticsRow
                    || (guidesListStartRow >= 0 && position >= guidesListStartRow && position < guidesListEndRow)) {
                return 7; // TextDetailSettingsCell (two-line wrap-safe layout)
            } else if (position == accountVaultRow || position == accountExportImportRow
                    || position == batteryAutostartRow
                    || position == postButtonsRow
                    || position == antiSpamRow || position == colemailerBroadcastRow || position == tempMailRow || position == versionsRow || position == presenceWatchlistRow) {
                return 2; // TextSettingsCell
            } else if (position == specialSectionRow || position == vaultSectionRow ||
                       position == chatUiSectionRow || position == newsSectionRow || position == appearanceSectionRow ||
                       position == broadcastSectionRow || position == guidesSectionRow || position == aboutSectionRow ||
                       position == networkSectionRow || position == resourceSectionRow || position == sandboxSectionRow ||
                       position == botsSectionRow) {
                return 3; // ShadowSectionCell
            }
            return 1; // TextCheckCell
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            View view;
            switch (viewType) {
                case 0:
                    view = new HeaderCell(mContext);
                    break;
                case 1:
                    view = new TextCheckCell(mContext);
                    break;
                case 2:
                    view = new TextSettingsCell(mContext);
                    break;
                case 7:
                    view = new TextDetailSettingsCell(mContext);
                    break;
                case 3:
                default:
                    view = new ShadowSectionCell(mContext);
                    break;
                case 4:
                    view = new TextInfoPrivacyCell(mContext);
                    break;
                case 5:
                    view = new ColgramMenuChrome.HeroBannerCell(mContext);
                    view.setTag(RecyclerListView.TAG_NOT_SECTION);
                    break;
                case 6:
                    ColgramUiKit.LiveTelemetryCardView telemetryCard = new ColgramUiKit.LiveTelemetryCardView(mContext);
                    telemetryCard.setExternalDriven(true);
                    view = telemetryCard;
                    view.setTag(RecyclerListView.TAG_NOT_SECTION);
                    break;
                case 8:
                    view = new ColgramUiKit.KolitiTipBannerCell(mContext, resourceProvider);
                    view.setTag(RecyclerListView.TAG_NOT_SECTION);
                    break;
            }
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, null);
            if (position == guidesHubRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_settings_hub");
            } else if (position == maxAnonymityRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_privacy_maxanon");
            } else if (position == ghostReadRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_privacy_ghost");
            } else if (position == antiDeleteRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_privacy_antidelete");
            } else if (position == editHistoryRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_privacy_history");
            } else if (position == cloakEnabledRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_privacy_cloak");
            } else if (position == antiReactionsRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_privacy_reactions");
            } else if (position == antiPingBigGroupsRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_chats_antiping");
            } else if (position == adBlockRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_chats_adblock");
            } else if (position == quickBarRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_chats_quickbar");
            } else if (position == designStudioRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_design_studio");
            } else if (position == selectionCircleModeRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_chats_selection_circle");
            } else if (position == bottomBarRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_design_bottombar");
            } else if (position == menuEffectsRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_battery_mode");
            } else if (position == trafficSaverModeRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_traffic_saver");
            } else if (position == infiniteStorageRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_infinite_storage");
            } else if (position == alwaysBackgroundRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_battery_bg");
            } else if (position == filesHubRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_files_hub");
            } else if (position == settingsBackupRow) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_settings_backup");
            }
            switch (holder.getItemViewType()) {
                case 6: {
                    ColgramUiKit.LiveTelemetryCardView card = (ColgramUiKit.LiveTelemetryCardView) holder.itemView;
                    card.bindTheme();
                    card.refreshTelemetry();
                    break;
                }
                case 8: {
                    ColgramUiKit.KolitiTipBannerCell tipCell = (ColgramUiKit.KolitiTipBannerCell) holder.itemView;
                    final String gId = getCategoryGuideId();
                    tipCell.bind(
                            "Подсказка Колити-учителя",
                            getCategoryKolitiTip(),
                            gId != null ? "Показать" : "Гайды",
                            category == CATEGORY_NETWORK ? ColgramMenuChrome.COLOR_EMERALD : ColgramMenuChrome.COLOR_VIOLET,
                            () -> {
                                if (gId != null) {
                                    ColgramGuideSheet.showGuide(ColgramSettingsActivity.this, gId);
                                } else {
                                    ColgramGuideSheet.showAllGuidesHub(getParentActivity(), ColgramSettingsActivity.this);
                                }
                            });
                    break;
                }
                case 5: {
                    ColgramMenuChrome.HeroBannerCell hero = (ColgramMenuChrome.HeroBannerCell) holder.itemView;
                    org.colgram.core.ColgramSecurityDefender.AuditReport dr =
                            org.colgram.core.ColgramSecurityDefender.getLatestReport();
                    boolean maxAnon = ColgramConfig.isMaxAnonymityEnabled();
                    Context heroCtx = getContext();
                    boolean sysWideHero = heroCtx != null
                            && (systemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(heroCtx));
                    boolean warpHero = ColgramConfig.isWarpEnabled() && org.colgram.core.ColgramWarpTunnel.isConnected();
                    boolean extVpnHero = isAndroidVpnActive() || "running".equals(subscriptionTunnelStatus(heroCtx));
                    ColgramProxyManager.ProxyItem activeRoute = ColgramProxyManager.getCurrentActiveProxy();
                    boolean userProxyHero = heroCtx != null && ColgramProxyManager.isProxyEnabled(heroCtx)
                            && activeRoute != null && !activeRoute.isLocalDpi();
                    String unifiedStatus = ColgramDpiBypass.unifiedUserStatus(
                            sysWideHero, extVpnHero, warpHero, userProxyHero);
                    int accent = maxAnon ? ColgramMenuChrome.COLOR_EMERALD : ColgramMenuChrome.COLOR_BLUE;
                    String pill = dr != null ? (dr.scorePercent + "%") : unifiedStatus;
                    String sub = "Обход: " + unifiedStatus
                            + " · Сейф: " + (ColgramConfig.isAntiDeleteEnabled() ? "ВКЛ" : "ВЫКЛ");
                    hero.bind(R.drawable.outline_shield_check, accent,
                            "Настройки Colgram", sub, pill,
                            maxAnon ? "Макс. приватность" : "Приватность",
                            ColgramConfig.isDohEnabled() ? "DoH активен" : "Обычный DNS",
                            ColgramConfig.isAlwaysBackgroundEnabled() ? "Фон 24/7" : "Экономный фон",
                            ColgramBuildFlags.KOLITI_ENABLED ? "Koliti ИИ" : "Стандарт");
                    boolean bypassLive = "WARP".equals(unifiedStatus)
                            || "АКТИВЕН".equals(unifiedStatus)
                            || "ВСЕ ПРИЛОЖЕНИЯ".equals(unifiedStatus)
                            || "VPN".equals(unifiedStatus)
                            || "ПРОКСИ".equals(unifiedStatus);
                    hero.setLivePulse(bypassLive, bypassLive ? ColgramMenuChrome.COLOR_EMERALD : accent);
                    ColgramMenuChrome.Motion.playHeroEntrance(hero);
                    break;
                }
                case 0: {
                    HeaderCell headerCell = (HeaderCell) holder.itemView;
                    if (position == vaultHeaderRow) {
                        headerCell.setText("Приватность, Невидимка и Анти-удаление");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFFB91C3C, 0xFFFF4D6D);
                    } else if (position == chatUiHeaderRow) {
                        headerCell.setText("Чаты, Интерфейс и Уведомления");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFF6D28D9, 0xFFA78BFA);
                    } else if (position == networkHeaderRow) {
                        headerCell.setText("Сеть и обход блокировок");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFF047857, 0xFF34D399);
                    } else if (position == resourceHeaderRow) {
                        headerCell.setText("Память, Файлы и Батарея");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFF1D4ED8, 0xFF60A5FA);
                    } else if (position == sandboxHeaderRow) {
                        headerCell.setText("Аккаунты и Резервные копии");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFFB45309, 0xFFFBBF24);
                    } else if (position == botsHeaderRow) {
                        headerCell.setText("Инструменты, Рассылки и Система");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFF0F766E, 0xFF2DD4BF);
                    } else if (position == hubCategoriesHeaderRow) {
                        headerCell.setText("Разделы настроек");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFF1D4ED8, 0xFF60A5FA);
                    } else if (position == newsHeaderRow) {
                        headerCell.setText("Новости и лента (Telegram Premium)");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFF0284C7, 0xFF38BDF8);
                    } else if (position == appearanceHeaderRow) {
                        headerCell.setText("Интерфейс и внешний вид");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFF6D28D9, 0xFFA78BFA);
                    } else if (position == broadcastHeaderRow) {
                        headerCell.setText("Рассылка и автоматизация");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFF0891B2, 0xFF22D3EE);
                    } else if (position == guidesHeaderRow) {
                        headerCell.setText("Гайды и интерактивное обучение");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFF0284C7, 0xFF38BDF8);
                    } else if (position == aboutHeaderRow) {
                        headerCell.setText("О Colgram");
                        ColgramMenuChrome.styleHeader(headerCell, 0xFF047857, 0xFF34D399);
                    }
                    break;
                }
                case 1: {
                    TextCheckCell checkCell = (TextCheckCell) holder.itemView;
                    checkCell.setColgramWrapTitle(true);
                    if (position == fakeChatToggleRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_ROSE, R.drawable.msg_secret);
                        checkCell.setTextAndValueAndCheck("Показывать фейк-чат в меню чатов",
                                "Добавляет пункт «Открыть в фейк-чате» в меню (⋮) обычных диалогов",
                                ColgramConfig.isFakeChatEnabled(), true, false);
                    } else if (position == infiniteStorageRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.msg_folders);
                        checkCell.setColgramWrapTitle(true);
                        int pinnedCnt = org.colgram.core.ColgramInfiniteStorage.getPinnedAntiDeleteCount(mContext);
                        String pinNote = pinnedCnt > 0 ? (" · защищено анти-уд.: " + pinnedCnt) : "";
                        checkCell.setTextAndValueAndCheck("Бесконечное хранилище (умный кэш + облако)",
                                org.colgram.core.ColgramInfiniteStorage.formatSettingsSubtitle(mContext) + pinNote,
                                org.colgram.core.ColgramStorageCapEnforcer.isSingularInfiniteModeEnabled()
                                        || org.colgram.core.ColgramInfiniteStorage.isEnabled(mContext), true, true);
                    } else if (position == trafficSaverAntiDeleteRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.msg_delete);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Сохранять медиа для антиудаления",
                                "Даже при экономии трафика фото, голосовые, кружки и видео в ЛС сохраняются для анти-удаления",
                                org.colgram.core.ColgramTrafficSaver.isPreserveAntiDeleteMedia(mContext), true, true);
                    } else if (position == lazyShadowVaultRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_archive);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Ленивый сейф анти-удаления (Shadow Vault)",
                                "Не скачивает тяжелые медиа заранее при получении сообщений",
                                ColgramShieldConfig.isLazyShadowVaultEnabled(), true, true);
                    } else if (position == malwareShieldRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.outline_shield_check);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Щит от вредоносных и тяжёлых APK",
                                "Предупреждает при загрузке APK / архивов и опасных вложений",
                                ColgramShieldConfig.isMalwareDownloadShieldEnabled(), true, false);
                    } else if (position == colemailerCommandsRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_bot);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Команды ColeMailer (!инструкция)",
                                "Обрабатывает исходящие команды !инструкция / !рассылка в «Избранном»",
                                ColgramConfig.isColemailerCommandsEnabled(), true, true);
                    } else if (position == spamGuardMasterRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.outline_shield_check);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Антиспам-детектор спам-пингов",
                                "Главный выключатель 3-уровневого фильтра рекламы, спам- и скрытых пингов",
                                ColgramConfig.isSpamGuardEnabled(), true, true);
                    } else if (position == antiPingBigGroupsRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_VIOLET, R.drawable.msg_block);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Анти-пинг в группах (без звука и @)",
                                "Глушит звук и значок @ на спам-пингах, текст остаётся читаемым",
                                ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled(), true, true);
                    } else if (position == collapseSpamPingsRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_AMBER, R.drawable.msg_clear);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Скрывать текст спам-пингов",
                                "Сворачивает только спам- и скрытые пинги в ваш адрес (обычные сообщения не трогает)",
                                ColgramShieldConfig.isCollapseSpamPingsEnabled(), true, true);
                    } else if (position == autoClearMentionsRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_check_s);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Авто-сброс серверных @упоминаний от спамеров",
                                "Снимает спам-бейдж «@» на сервере (и в обычном Telegram) даже в Невидимке, без прочтения чата",
                                ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled(), true, true);
                    } else if (position == cloakEnabledRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_VIOLET, R.drawable.settings_devices);
                        checkCell.setTextAndCheck("Маскировка модели и системы", ColgramConfig.isCloakEnabled(), true);
                    } else if (position == antiDeleteRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.msg_delete);
                        checkCell.setTextAndValueAndCheck("Анти-удаление сообщений и постов",
                                "Сохраняет удалённые в чатах и каналах · в каждом чате можно разрешить удаление через меню (⋮)",
                                ColgramConfig.isAntiDeleteEnabled(), true, true);
                    } else if (position == preserveMediaRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_AMBER, R.drawable.msg_media);
                        checkCell.setTextAndCheck("Защита медиафайлов от удаления", ColgramConfig.isPreserveMediaEnabled(), true);
                    } else if (position == antiDeleteGroupsChannelsMediaRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_TEAL, R.drawable.msg_groups);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Авто-медиа анти-удаления в группах и каналах", ColgramConfig.isAntiDeleteGroupsChannelsMediaEnabled(), true);
                    } else if (position == autoPinNeverExpireRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.msg_pin);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Не удалять закреплённые медиа анти-удаления по сроку", ColgramConfig.isAutoPinNeverExpire(), true);
                    } else if (position == editHistoryRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_edit);
                        checkCell.setTextAndCheck("Сохранять историю редакций текста", ColgramConfig.isEditHistoryEnabled(), true);
                    } else if (position == antiDeleteHighlightRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_ROSE, R.drawable.msg_info);
                        checkCell.setTextAndCheck("Показывать метку «Удалено»", ColgramConfig.isAntiDeleteHighlightEnabled(), true);
                    } else if (position == antiDeleteSelfRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_archive);
                        checkCell.setTextAndCheck("Сохранять свои удалённые сообщения", ColgramConfig.isAntiDeleteSelfEnabled(), true);
                    } else if (position == antiDeleteWipeRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_SLATE, R.drawable.msg_clear);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Стирать текст новых удалений (без архивации)", ColgramConfig.isAntiDeleteWipeEnabled(), true);
                    } else if (position == autoHidePhoneRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_TEAL, R.drawable.settings_privacy);
                        checkCell.setTextAndCheck("Скрывать номер телефона при входе", ColgramConfig.isAutoHidePhoneEnabled(), true);
                    } else if (position == saveOneTimeMediaRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.msg_view_file);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Сохранять одноразовые (без ограничений)", ColgramConfig.isSaveOneTimeMediaEnabled(), true);
                    } else if (position == hideScreenshotNotifyRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_VIOLET, R.drawable.msg_photos);
                        checkCell.setTextAndCheck("Скрывать уведомление о скриншоте", ColgramConfig.isHideScreenshotNotifyEnabled(), true);
                    } else if (position == forwardNoQuoteRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CYAN, R.drawable.msg_forward);
                        checkCell.setTextAndCheck("Пересылка без автора (NoQuote)", ColgramConfig.isForwardNoQuoteEnabled(), true);
                    } else if (position == showMessageSecondsRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_online);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Секунды во времени сообщений (HH:mm:ss)", ColgramConfig.isShowMessageSecondsEnabled(), true);
                    } else if (position == showMessageIdRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_copy);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Кнопка «Копировать ID» в меню сообщений", ColgramConfig.isShowMessageIdEnabled(), false);
                    } else if (position == quickBarRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_ROSE, R.drawable.msg_list);
                        checkCell.setTextAndCheck("Панель быстрого доступа (чаты)", ColgramConfig.isQuickBarEnabled(), true);
                    } else if (position == maxAnonymityRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.outline_shield_check);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Максимальная анонимность (включить всё)", ColgramConfig.isMaxAnonymityEnabled(), true);
                    } else if (position == ghostReadRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_VIOLET, R.drawable.msg_secret);
                        checkCell.setTextAndCheck("Не отправлять отчет о прочтении", ColgramConfig.isGhostReadEnabled(), true);
                    } else if (position == ghostAutoFlushRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_VIOLET, R.drawable.msg_check_s);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Отправлять прочтения при выходе из невидимки",
                                "Если выкл., чаты, прочитанные в невидимке, останутся непрочитанными на сервере и в обычном Telegram",
                                ColgramConfig.isGhostAutoFlushOnDisableEnabled(), true, true);
                    } else if (position == ghostTypingRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_edit);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Скрывать «печатает...» и запись аудио", ColgramConfig.isGhostTypingEnabled(), true);
                    } else if (position == ghostOnlineRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_TEAL, R.drawable.msg_online);
                        checkCell.setTextAndCheck("Скрывать онлайн статус", ColgramConfig.isGhostOnlineEnabled(), true);
                    } else if (position == alwaysOnlineRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.msg_online);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Вечно в сети",
                                "Поддерживает онлайн-статус (взаимоисключающе с «Скрывать онлайн»)",
                                ColgramConfig.isAlwaysOnlineEnabled(), true, true);
                    } else if (position == observedLastSeenRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_recent);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Замеченный онлайн при «недавно»",
                                "Показывать время последней замеченной активности, если точный статус скрыт",
                                ColgramConfig.isObservedLastSeenEnabled(), true, true);
                    } else if (position == stealthStoriesRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_AMBER, R.drawable.msg_viewchats);
                        checkCell.setTextAndCheck("Анонимный просмотр историй", ColgramConfig.isStealthStoriesEnabled(), true);
                    } else if (position == hidePhoneLocalRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CYAN, R.drawable.settings_calls);
                        checkCell.setTextAndCheck("Скрывать свой номер в интерфейсе", ColgramConfig.isHidePhoneLocalEnabled(), true);
                    } else if (position == contactSyncOptInRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_contacts);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Синхронизация контактов",
                                "Выключено по умолчанию: не загружает контакты телефона в Telegram",
                                ColgramConfig.isContactSyncOptInEnabled(), true, true);
                    } else if (position == bypassFlagSecureRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.msg_photos);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Разрешить скриншоты везде (FLAG_SECURE)", ColgramConfig.isBypassFlagSecureEnabled(), true);
                    } else if (position == confirmCallsRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_calls);
                        checkCell.setTextAndCheck("Подтверждение исходящих звонков", ColgramConfig.isConfirmCallsEnabled(), true);
                    } else if (position == confirmStickersRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_AMBER, R.drawable.msg_photo_sticker);
                        checkCell.setTextAndCheck("Подтверждение отправки стикеров", ColgramConfig.isConfirmStickersEnabled(), true);
                    } else if (position == confirmLinksRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_ROSE, R.drawable.msg_link);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Подтверждение открытия внешних ссылок", ColgramConfig.isConfirmLinksEnabled(), false);
                    } else if (position == autoProxyRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CYAN, R.drawable.msg_speed);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Самоподключение прокси, если Telegram не отвечает",
                                ColgramConfig.isAutoProxyEnabled(), true);
                    } else if (position == dohRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.msg_secret);
                        checkCell.setTextAndCheck("DNS-over-HTTPS (шифрованный DNS)", ColgramConfig.isDohEnabled(), true);
                    } else if (position == builtinProxyRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_download);
                        checkCell.setTextAndCheck("Обновлять каталог MTProto / SOCKS5", ColgramConfig.isBuiltinProxyEnabled(), true);
                    } else if (position == proxyBrowserRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_TEAL, R.drawable.msg_link2);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Открывать ссылки в защищенном браузере", ColgramConfig.isProxyBrowserEnabled(), true);
                    } else if (position == sandboxStorageRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_AMBER, R.drawable.msg_folders);
                        checkCell.setTextAndCheck("Изолировать файлы в папке Colgram", ColgramConfig.isSandboxStorageEnabled(), true);
                    } else if (position == menuEffectsRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CYAN, R.drawable.msg_theme);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck("Эффекты и волны в меню",
                                "Сияние, волны баннеров, блики, ripple и анимации",
                                org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled(), true, true);
                    } else if (position == alwaysBackgroundRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.settings_power);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Постоянная работа в фоне и автозапуск", ColgramConfig.isAlwaysBackgroundEnabled(), true);
                    } else if (position == pinnedBgNotificationRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_SLATE, R.drawable.msg_notifications);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck(
                                "Постоянное тихое уведомление (для MIUI/ColorOS)",
                                "Выключено — нет лишнего уведомления, если нет ботов/рассылок (они закрепляют его сами); для отдельного удержания фона включите и «Постоянная работа в фоне»",
                                ColgramConfig.isPinnedBackgroundNotificationEnabled(), true, true);
                    } else if (position == dcRemapRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_speed_fast);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck(
                                "Обход без прокси: звонить на доступный адрес Telegram",
                                ColgramConfig.isDcRemapEnabled(), true);
                    } else if (position == excludeStockTgFromVpnRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_SLATE, R.drawable.outline_shield_check);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck(
                                "Исключить обычный Telegram из VPN/обхода",
                                "Не направлять org.telegram.messenger через системный обход и WARP",
                                ColgramConfig.isExcludeStockTelegramFromVpn(), true, false);
                    } else if (position == filterOtherTgAppsRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_SLATE, R.drawable.msg_notifications);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndValueAndCheck(
                                "Фильтровать уведомления других Telegram",
                                "Отменять рекламу и в обычном Telegram / форках (по умолчанию только Colgram)",
                                ColgramConfig.isFilterOtherTelegramAppsEnabled(), true, true);
                    } else if (position == systemDpiRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.outline_shield_check);
                        Context ctx = getContext();
                        boolean sysActive = systemDpiPending
                                || (ctx != null && org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(ctx));
                        checkCell.setTextAndValueAndCheck("Обход для всех приложений",
                                systemDpiStatusLine(), sysActive, true, true);
                    } else if (position == ipv6BypassRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_SLATE, R.drawable.msg_link);
                        checkCell.setTextAndCheck("Обход по IPv6 без прокси",
                                ColgramConfig.isIpv6BypassEnabled(), true);
                    } else if (position == botRealtimeRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CYAN, R.drawable.msg_bots);
                        checkCell.setColgramWrapTitle(true);
                        checkCell.setTextAndCheck("Получать сообщения бота в реальном времени",
                                !ColgramBotSync.isPassiveBotMode(getContext(), currentAccount), true);
                    } else if (position == adBlockRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.outline_shield_check);
                        checkCell.setTextAndValueAndCheck("Блокировать рекламу Telegram",
                                "Вырезает спонсорские посты в каналах, промо-чаты и видеорекламу",
                                ColgramPremiumConfig.isBlockSponsoredAdsEnabled(), true, true);
                    } else if (position == bypassNoForwardsRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_forward);
                        checkCell.setTextAndValueAndCheck("Копирование и сохранение из закрытых каналов",
                                "Снимает ограничение на пересылку и сохранение контента",
                                ColgramPremiumConfig.isBypassNoForwardsEnabled(), true, true);
                    } else if (position == downloadSpeedBoostRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_speed_fast);
                        checkCell.setTextAndValueAndCheck("Ускорение загрузки фото и медиа",
                                "Параллельные соединения для быстрого открытия картинок и ленты Новостей",
                                org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled(), true, true);
                    } else if (position == newsTabToggleRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_BLUE, R.drawable.msg_channel);
                        checkCell.setTextAndValueAndCheck("Вкладка «Новости» в нижней панели",
                                "Быстрый доступ к ленте каналов с главного экрана",
                                ColgramBottomBarConfig.isNativeTabEnabled(org.colgram.core.ColgramBottomBarPolicy.KEY_NEWS), true, true);
                    } else if (position == newsCompactModeRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CYAN, R.drawable.msg_list);
                        checkCell.setTextAndValueAndCheck("Компактный дайджест по умолчанию",
                                "Плотные строки с миниатюрами 1:1 как в Telegram Premium (иначе — полный вид)",
                                org.colgram.core.ColgramNewsConfig.isCompactMode(mContext), true, true);
                    } else if (position == newsAutoTranslateRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_translate);
                        checkCell.setTextAndValueAndCheck("Автоперевод иностранных постов",
                                "Переводит публикации на других языках на русский прямо в ленте",
                                org.colgram.core.ColgramNewsConfig.isAutoTranslateEnabled(mContext), true, true);
                    } else if (position == newsChannelStripRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_VIOLET, R.drawable.msg_viewchats);
                        checkCell.setTextAndValueAndCheck("Показывать полосу аватаров каналов",
                                "Быстрая фильтрация по каналам под строкой поиска",
                                org.colgram.core.ColgramNewsConfig.isChannelStripVisible(mContext), true, true);
                    } else if (position == fakeChatStealthRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.msg_secret);
                        checkCell.setTextAndValueAndCheck("Строгий режим 1:1 в фейк-чатах",
                                "Убирает вспомогательные подсказки — фейк-чат выглядит полностью как обычный Telegram",
                                org.colgram.core.ColgramFakeChatStore.isStealthModeEnabled(mContext), true, true);
                    } else if (position == fakeChatSoundsRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_TEAL, R.drawable.msg_notifications);
                        checkCell.setTextAndValueAndCheck("Звуки отправки в фейк-чатах",
                                "Воспроизводить системные звуки отправки/получения сообщений",
                                org.colgram.core.ColgramFakeChatStore.isSoundsEnabled(mContext), true, true);
                    } else if (position == fakeChatWallpaperRow) {
                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_AMBER, R.drawable.msg_theme);
                        checkCell.setTextAndValueAndCheck("Наследовать обои чатов",
                                "Использовать активный фон темы Telegram в фейк-чатах и диалогах",
                                ColgramConfig.isChatWallpaperEnabled(), true, true);
                    }
                    break;
                }
                case 2: {
                    TextSettingsCell settingsCell = (TextSettingsCell) holder.itemView;
                    if (position == accountVaultRow) {
                        ColgramMenuChrome.applySettingIcon(settingsCell, R.drawable.settings_account, ColgramMenuChrome.COLOR_INDIGO);
                        settingsCell.setTextAndValue("Сейф аккаунтов (без лимита)",
                                "открыть", true);
                    } else if (position == accountExportImportRow) {
                        ColgramMenuChrome.applySettingIcon(settingsCell, R.drawable.msg_archive, ColgramMenuChrome.COLOR_TEAL);
                        settingsCell.setTextAndValue("Экспорт / импорт аккаунтов",
                                ".colgram-acc", true);
                    } else if (position == batteryAutostartRow) {
                        ColgramMenuChrome.applySettingIcon(settingsCell, R.drawable.settings_power, ColgramMenuChrome.COLOR_EMERALD);
                        boolean exempt = org.colgram.core.ColgramPowerGuard.isBatteryExemptionGranted(getContext());
                        settingsCell.setTextAndValue("Эко-фон 24/7 и автозапуск",
                                exempt ? "вкл · автозапуск" : "нужно разрешение", true);
                    } else if (position == antiSpamRow) {
                        ColgramMenuChrome.applySettingIcon(settingsCell, R.drawable.msg_block, ColgramMenuChrome.COLOR_CRIMSON);
                        settingsCell.setTextAndValue("Антиспам и Colemailer",
                                "открыть", true);
                    } else if (position == colemailerBroadcastRow) {
                        ColgramMenuChrome.applySettingIcon(settingsCell, R.drawable.msg_send, ColgramMenuChrome.COLOR_INDIGO);
                        settingsCell.setTextAndValue("Рассыльщик (Colemailer)",
                                "шаблоны", true);
                    } else if (position == tempMailRow) {
                        ColgramMenuChrome.applySettingIcon(settingsCell, R.drawable.msg_send, ColgramMenuChrome.COLOR_CYAN);
                        settingsCell.setTextAndValue("Временная почта (Temp Mail)",
                                "открыть", true);
                    } else if (position == versionsRow) {
                        ColgramMenuChrome.applySettingIcon(settingsCell, R.drawable.msg_download, ColgramMenuChrome.COLOR_EMERALD);
                        settingsCell.setTextAndValue("Версии и обновления Colgram",
                                "открыть", false);
                    } else if (position == presenceWatchlistRow) {
                        ColgramMenuChrome.applySettingIcon(settingsCell, R.drawable.msg_online, ColgramMenuChrome.COLOR_INDIGO);
                        settingsCell.setTextAndValue("Отслеживаемые контакты",
                                org.colgram.core.ColgramPresenceWatchlistStore.getVipCount() + "/" + org.colgram.core.ColgramPresenceWatchlistStore.MAX_VIP_USERS, true);
                    } else if (position == postButtonsRow) {
                        ColgramMenuChrome.applySettingIcon(settingsCell, R.drawable.msg_bots, ColgramMenuChrome.COLOR_VIOLET);
                        ColgramPostButtonsStore.BotRecord bot = ColgramPostButtonsStore.getGlobalBot(getContext());
                        boolean ru = ColgramPostButtonsBridge.isRuLocale();
                        String botVal = bot != null && bot.hasValidToken()
                                ? bot.displayHandle()
                                : (ru ? "настроить" : "setup");
                        settingsCell.setTextAndValue(
                                ru ? "Кнопки постов (каналы и боты)" : "Post Buttons (Channels & Bots)",
                                botVal, true);
                    }
                    break;
                }
                case 7: {
                    TextDetailSettingsCell detailCell = (TextDetailSettingsCell) holder.itemView;
                    detailCell.setMultilineDetail(true);
                    if (position == guidesHubRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Видео-гайды и пошаговое обучение",
                                "Анимированные инструкции и подсветка: рассылки, обход, фейк-чаты, приватность",
                                R.drawable.msg_info, ColgramMenuChrome.COLOR_CYAN, true, true);
                    } else if (position == designStudioRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Конструктор дизайна, обои и эффекты",
                                "Темы, цвета, волны в меню, живые обои и стиль интерфейса",
                                R.drawable.msg_theme, ColgramMenuChrome.COLOR_VIOLET, true, true);
                    } else if (position == privacyAdvancedToggleRow) {
                        int privacyAdvCount = 9;
                        ColgramMenuChrome.applyDetailIcon(detailCell,
                                privacyAdvancedExpanded ? "Скрыть доп. приватность" : "Доп. приватность и подтверждения",
                                privacyAdvancedExpanded
                                        ? "Свернуть настройки номера, контактов, скриншотов и подтверждений"
                                        : "Скрытие номера, контакты, одноразовые медиа, FLAG_SECURE, подтверждения (" + privacyAdvCount + ")",
                                R.drawable.msg_secret, ColgramMenuChrome.COLOR_SLATE, false);
                    } else if (position == networkAdvancedToggleRow) {
                        int networkAdvCount = 16;
                        ColgramMenuChrome.applyDetailIcon(detailCell,
                                networkAdvancedExpanded ? "Скрыть расширенные настройки сети" : "Расширенные настройки сети и прокси",
                                networkAdvancedExpanded
                                        ? "Свернуть WARP, подписку, публичные прокси, DoH, IPv6 и маршруты"
                                        : "WARP, VPN-подписка, публичные прокси, DoH, IPv6, звонки и браузер (" + networkAdvCount + ")",
                                R.drawable.msg_speed, ColgramMenuChrome.COLOR_SLATE, false);
                    } else if (position == storageAdvancedToggleRow) {
                        int storageAdvCount = 3;
                        ColgramMenuChrome.applyDetailIcon(detailCell,
                                storageAdvancedExpanded ? "Скрыть доп. опции хранилища" : "Доп. опции хранилища и защиты",
                                storageAdvancedExpanded
                                        ? "Свернуть Shadow Vault, песочницу и щит APK"
                                        : "Shadow Vault, песочница хранилища и щит APK (" + storageAdvCount + ")",
                                R.drawable.msg_folders, ColgramMenuChrome.COLOR_SLATE, false);
                    } else if (position == toolsAdvancedToggleRow) {
                        int toolsAdvCount = 2;
                        ColgramMenuChrome.applyDetailIcon(detailCell,
                                toolsAdvancedExpanded ? "Скрыть диагностику ботов" : "Диагностика и реалтайм Bot API",
                                toolsAdvancedExpanded
                                        ? "Свернуть Bot API тест и реалтайм-режим бота"
                                        : "Реалтайм-режим бота и проверка Bot API (" + toolsAdvCount + ")",
                                R.drawable.msg_bots, ColgramMenuChrome.COLOR_SLATE, false);
                    } else if (position == bottomBarRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Нижняя панель и вкладки",
                                ColgramBottomBarConfig.getSummaryText(),
                                R.drawable.msg_list, ColgramMenuChrome.COLOR_INDIGO, true, true);
                    } else if (position == liveWallpaperRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Живые обои и волны чатов",
                                org.colgram.core.ColgramLiveWallpaper.styleLabel(ColgramConfig.getLiveWallpaperStyle()),
                                R.drawable.msg_theme, ColgramMenuChrome.COLOR_ROSE, true, true);
                    } else if (position == settingsBackupRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Бэкап аккаунтов и настроек (AES-256)",
                                "Экспорт и импорт резервной копии",
                                R.drawable.msg_pin_code, ColgramMenuChrome.COLOR_TEAL, false, true);
                    } else if (position == pluginsRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Плагины: маркетплейс, exteraGram, Python",
                                "Открыть каталог и установленные модули",
                                R.drawable.msg_customize, ColgramMenuChrome.COLOR_VIOLET, true, true);
                    } else if (position == autoReplyRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Автоответчик и ключевые слова",
                                "Шаблоны ответов и график «Нет на месте»",
                                R.drawable.msg_reply_small, ColgramMenuChrome.COLOR_BLUE, true, true);
                    } else if (position == botTestRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Проверка Bot API (имя и описание)",
                                botTestSummary(),
                                R.drawable.msg_bots, ColgramMenuChrome.COLOR_INDIGO, true);
                    } else if (position == dataSettingsRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Экономия трафика и автозагрузка",
                                "Настроить кэш, медиа и расход сети",
                                R.drawable.settings_data, ColgramMenuChrome.COLOR_BLUE, true, true);
                    } else if (position == colgramNotificationsRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Уведомления Colgram",
                                org.colgram.core.ColgramNotificationPrefs.formatSummary(),
                                R.drawable.msg_notifications, ColgramMenuChrome.COLOR_BLUE, true, true);
                    } else if (position == antiReactionsRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Анти-реакции (чаты и папки)",
                                ColgramAntiReactionsHelper.getSettingsSummary(currentAccount),
                                R.drawable.msg_reactions, ColgramMenuChrome.COLOR_ROSE, true, true);
                    } else if (position == premiumRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Colgram Premium+",
                                "Теги в Избранном, 0 рекламы, локальный STT и переводчик",
                                R.drawable.msg_reactions, ColgramMenuChrome.COLOR_VIOLET, true, true);
                    } else if (position == localProfileRow) {
                        boolean localOn = org.colgram.core.ColgramLocalProfileStore.isEnabled(currentAccount);
                        String localSub = localOn
                                ? "Локально · видите только вы · ВКЛ"
                                : "Локально · видите только вы";
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Спец. настройки профиля и подарки",
                                localSub,
                                R.drawable.msg_gift_premium, ColgramMenuChrome.COLOR_CRIMSON, true, true);
                    } else if (position == fakeChatListRow) {
                        int count = org.colgram.core.ColgramFakeChatStore.getThreadCount(mContext, currentAccount);
                        String sub = count > 0
                                ? ("Изолированная песочница · диалогов: " + count)
                                : "Изолированная песочница · создать или перенести диалог";
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Фейк-чаты (Песочница)",
                                sub,
                                R.drawable.msg_discussion, ColgramMenuChrome.COLOR_INDIGO, true, true);
                    } else if (position == filesHubRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Диспетчер файлов, папка Colgram и кэш",
                                ColgramStorageSandbox.getRootPath(getContext()) + " · кэш и структура диска",
                                R.drawable.msg_folders, ColgramMenuChrome.COLOR_EMERALD, true, true);
                    } else if (position == storageCapRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Лимит локального кэша",
                                org.colgram.core.ColgramStorageCapEnforcer.formatSingularSettingsSubtitle(mContext),
                                R.drawable.msg_clearcache, ColgramMenuChrome.COLOR_AMBER, true);
                    } else if (position == cloakModelRow) {
                        String detail = ConnectionsManager.colgramIsDeviceIdentityRestartPending()
                                ? (ConnectionsManager.colgramGetLiveWireModel()
                                        + " → " + ConnectionsManager.colgramGetConfiguredWireModel()
                                        + " (перезапуск)")
                                : (ConnectionsManager.colgramGetLiveWireModel()
                                        + " · " + ConnectionsManager.colgramGetLiveWireSystemVersion()
                                        + " · " + ConnectionsManager.colgramGetLiveWireAppVersion());
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Профиль устройства",
                                detail, R.drawable.settings_devices, ColgramMenuChrome.COLOR_VIOLET, true);
                    } else if (position == sessionHygieneRow) {
                        boolean ru = ColgramPostButtonsBridge.isRuLocale();
                        ColgramMenuChrome.applyDetailIcon(detailCell,
                                ru ? "Гигиена сессии и выход" : "Session Hygiene & Egress",
                                ColgramSessionHygiene.getSettingsSummary(
                                        ru,
                                        ColgramConfig.isCloakEnabled(),
                                        ColgramConfig.isMaxAnonymityEnabled(),
                                        ColgramSessionHygiene.getActiveEgressMode()),
                                R.drawable.outline_shield_check, ColgramMenuChrome.COLOR_INDIGO, false);
                    } else if (position == currentProxyRow) {
                        ColgramProxyManager.ProxyItem active = ColgramProxyManager.getCurrentActiveProxy();
                        // Automatic failover deliberately keeps Telegram's persisted proxy
                        // preference off. The live route still needs to be shown as active.
                        boolean proxyOn = ColgramProxyManager.isProxyEnabled(getContext())
                                || active != null;
                        String proxyStr = !proxyOn
                                ? "прокси выключен"
                                : (active != null ? active.toString() : "включено, узел не определён");
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Выбрать публичный прокси",
                                proxyStr, R.drawable.msg_speed, ColgramMenuChrome.COLOR_CYAN, true);
                    } else if (position == ownProxyRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Мои прокси / t.me/proxy",
                                (ColgramProxyManager.isProxyEnabled(getContext())
                                        || ColgramProxyManager.getCurrentActiveProxy() != null)
                                        ? "Активный маршрут · открыть список прокси Telegram"
                                        : "Добавить t.me/proxy, webproxy (wss) или SOCKS5 вручную",
                                R.drawable.outline_shield_check, ColgramMenuChrome.COLOR_BLUE, true, true);
                    } else if (position == defenderRow) {
                        org.colgram.core.ColgramSecurityDefender.AuditReport dr =
                                org.colgram.core.ColgramSecurityDefender.getLatestReport();
                        String dVal = dr != null
                                ? dr.scorePercent + "% · закрыто " + dr.closedCount + "/" + dr.findings.size()
                                : (ColgramConfig.isDefenderEnabled() ? "авто-защита активна" : "выключен");
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Бот-защитник Telegram (дыры и утечки)",
                                dVal, R.drawable.outline_shield_check, ColgramMenuChrome.COLOR_EMERALD, true, true);
                    } else if (position == relayUrlRow) {
                        String relay = ColgramConfig.getRelayUrl();
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Реле-адрес для Bot API и почты",
                                relay.isEmpty() ? "не задан" : relay,
                                R.drawable.msg_link, ColgramMenuChrome.COLOR_TEAL, true);
                    } else if (position == proxyStatusRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Состояние прокси (нажмите для проверки)",
                                ColgramProxyDoctor.getStatusSummary(),
                                R.drawable.msg_info, ColgramMenuChrome.COLOR_AMBER, true);
                    } else if (position == directConnectionRow) {
                        String subscriptionState = subscriptionTunnelStatus(getContext());
                        boolean vpnActive = isAndroidVpnActive();
                        ColgramProxyManager.ProxyItem route = ColgramProxyManager.getCurrentActiveProxy();
                        boolean direct = !ColgramConfig.isWarpEnabled() && route != null && route.isLocalDpi()
                                && !ColgramProxyManager.isDcRemapActive()
                                && !ColgramConfig.isIpv6BypassEnabled() && !ColgramConfig.isAutoProxyEnabled()
                                && !ColgramProxyManager.isProxySelectionPending() && !vpnActive
                                && !"running".equals(subscriptionState) && !"starting".equals(subscriptionState)
                                && !"stopping".equals(subscriptionState) && !"consent".equals(subscriptionState);
                        boolean ownWarpUp = ColgramConfig.isWarpEnabled() && org.colgram.core.ColgramWarpTunnel.isUp();
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Обычный интернет · локальный слой",
                                direct ? "выбран · " + dpiStatusLine()
                                        : ownWarpUp ? "активен встроенный WARP"
                                        : vpnActive ? "активен Android VPN" : "нажмите для переключения",
                                R.drawable.outline_shield_plain_24, ColgramMenuChrome.COLOR_EMERALD, true);
                    } else if (position == publicProxyRow) {
                        String status = ColgramProxyManager.getProxySelectionStatus();
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Найти рабочий публичный прокси",
                                ColgramProxyManager.isProxySelectionPending() ? "проверяется · нажмите для отмены"
                                        : status == null || status.isEmpty() ? "проверить" : status,
                                R.drawable.msg_search, ColgramMenuChrome.COLOR_BLUE, true);
                    } else if (position == subscriptionNodeRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Узел / страна из подписки",
                                subscription.nodeLabel(),
                                R.drawable.msg_online, ColgramMenuChrome.COLOR_INDIGO, true);
                    } else if (position == callsRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Использовать для звонков",
                                ColgramCallRoutes.summary(),
                                R.drawable.settings_calls, ColgramMenuChrome.COLOR_EMERALD, true);
                    } else if (position == browserRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Использовать для браузера",
                                ColgramBrowserRoutes.summary(),
                                R.drawable.msg_link2, ColgramMenuChrome.COLOR_CYAN, false);
                    } else if (position == cacheSettingsRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Кэш: размер и срок хранения",
                                org.colgram.core.ColgramUnlimitedMemory.buildStatusSummary(mContext),
                                R.drawable.msg_clearcache, ColgramMenuChrome.COLOR_AMBER, true, true);
                    } else if (position == cloudflareWarpRow) {
                        detailCell.setEnabled(true);
                        detailCell.setAlpha(1.0f);
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Cloudflare WARP (встроенный обход)",
                                warpStatusLine(),
                                R.drawable.msg_speed, ColgramMenuChrome.COLOR_CRIMSON, true);
                    } else if (position == subscriptionRow) {
                        // The row says what is actually stored, never what the user hopes for:
                        // a link that parsed to nothing shows as absent, not as a tunnel waiting
                        // to start.
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Подписка (VPN на весь телефон)",
                                subscriptionStatusLine(),
                                R.drawable.msg_download, ColgramMenuChrome.COLOR_VIOLET, true, true);
                    } else if (position == catNetworkRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Обход и сеть",
                                buildHubNetworkSummary(mContext),
                                R.drawable.outline_shield_check, ColgramMenuChrome.COLOR_EMERALD, true, true);
                    } else if (position == catPrivacyRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Приватность и антиудаление",
                                buildHubPrivacySummary(),
                                R.drawable.msg_secret, ColgramMenuChrome.COLOR_CRIMSON, true, true);
                    } else if (position == catChatsRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Чаты и сообщения",
                                buildHubChatsSummary(),
                                R.drawable.msg_policy, ColgramMenuChrome.COLOR_ROSE, true, true);
                    } else if (position == catNewsRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Новости и лента",
                                buildHubNewsSummary(mContext),
                                R.drawable.msg_channel, ColgramMenuChrome.COLOR_BLUE, true, true);
                    } else if (position == catAppearanceRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Интерфейс и внешний вид",
                                buildHubAppearanceSummary(),
                                R.drawable.msg_theme, ColgramMenuChrome.COLOR_VIOLET, true, true);
                    } else if (position == catToolsRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Фейк-чаты и инструменты",
                                buildHubToolsSummary(mContext),
                                R.drawable.msg_folders, ColgramMenuChrome.COLOR_AMBER, true, true);
                    } else if (position == catBroadcastRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Рассылка и автоматизация",
                                buildHubBroadcastSummary(),
                                R.drawable.msg_send, ColgramMenuChrome.COLOR_CYAN, true, true);
                    } else if (position == catGuidesRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Гайды и обучение",
                                buildHubGuidesSummary(mContext),
                                R.drawable.msg_info, ColgramMenuChrome.COLOR_INDIGO, true, true);
                    } else if (position == catAboutRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "О Colgram",
                                "Версия " + org.telegram.messenger.BuildVars.BUILD_VERSION_STRING
                                        + " · " + (ColgramBuildFlags.KOLITI_ENABLED ? "Koliti AI" : "Основная")
                                        + " · обновления и диагностика",
                                R.drawable.msg_settings, ColgramMenuChrome.COLOR_SLATE,
                                downloadKolitiRow >= 0 || batteryExemptionStatusRow >= 0, true);
                    } else if (position == downloadKolitiRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Скачать Koliti AI (Qwen3.5-2B)",
                                "Полная сборка с офлайн ИИ Qwen3.5-2B + Vision (1.55 ГБ) напрямую из GitHub",
                                R.drawable.msg_download, ColgramMenuChrome.COLOR_EMERALD,
                                batteryExemptionStatusRow >= 0, true);
                    } else if (position == batteryExemptionStatusRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Фоновая работа ограничена системой",
                                "Нажмите один раз, чтобы разрешить работу без сна и снизить риск выгрузки",
                                R.drawable.settings_power, ColgramMenuChrome.COLOR_AMBER, false, true);
                    } else if (position == antiDeleteMaxMediaRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Лимит медиа для анти-удаления",
                                formatAntiDeleteMaxMediaLabel(ColgramConfig.getAntiDeleteMaxMediaMb())
                                        + " · нажмите, чтобы выбрать (20 / 50 / 100 / Без лимита)",
                                R.drawable.msg_media, ColgramMenuChrome.COLOR_AMBER, true);
                    } else if (position == categoryGuideRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, getCategoryGuideLabel(),
                                "Открыть анимированный пошаговый гайд с подсказками",
                                R.drawable.msg_info, ColgramMenuChrome.COLOR_CYAN, true, true);
                    } else if (position == selectionCircleModeRow) {
                        String curLabel = org.colgram.core.ColgramDesignConfig.getSelectionCircleModeLabel(
                                org.colgram.core.ColgramDesignConfig.getSelectionCircleMode());
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Цвет кружка выделения сообщений",
                                curLabel + " · без старого зелёного кружка",
                                R.drawable.msg_select, ColgramMenuChrome.COLOR_BLUE, true, true);
                    } else if (position == cleanTelegramPresetRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Экономный режим UI (для батареи)",
                                "Отключить все лишние эффекты и свечение в 1 тап",
                                R.drawable.settings_power, ColgramMenuChrome.COLOR_EMERALD, true);
                    } else if (position == trafficSaverModeRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Умная экономия батареи и трафика",
                                org.colgram.core.ColgramTrafficSaver.getModeLabel(mContext)
                                        + " · " + org.colgram.core.ColgramTrafficSaver.formatSavedSummary(mContext),
                                R.drawable.settings_data, ColgramMenuChrome.COLOR_TEAL, true, true);
                    } else if (position == infiniteStorageTrimNowRow) {
                        int pinnedCount = org.colgram.core.ColgramInfiniteStorage.getPinnedAntiDeleteCount(mContext);
                        String sub = "Удаляет .tmp и лишний кэш" + (pinnedCount > 0 ? (" · закреплено анти-уд.: " + pinnedCount) : " · медиа анти-уд. не трогает");
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Очистить .tmp и ужать кэш сейчас",
                                sub,
                                R.drawable.msg_clearcache, ColgramMenuChrome.COLOR_CYAN, true);
                    } else if (position == cloudVaultRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Бесконечное облако (Cloud Vault)",
                                org.colgram.core.ColgramCloudVault.formatSummary(mContext),
                                R.drawable.msg_folders, ColgramMenuChrome.COLOR_INDIGO, true, true);
                    } else if (position == newsOpenFeedRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Открыть ленту «Новости»",
                                "Мгновенная лента ваших каналов с превью и поиском",
                                R.drawable.msg_channel, ColgramMenuChrome.COLOR_BLUE, true, true);
                    } else if (position == newsDefaultTabRow) {
                        String tabLabel = org.colgram.core.ColgramNewsConfig.getDefaultTab(mContext)
                                == org.colgram.core.ColgramNewsConfig.TAB_ADDED ? "Добавлены" : "Для Вас";
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Вкладка по умолчанию",
                                tabLabel + " · нажмите для переключения",
                                R.drawable.msg_list, ColgramMenuChrome.COLOR_CYAN, true);
                    } else if (position == newsRefreshCacheRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Обновить ленту и сбросить кэш",
                                "Принудительно перезагрузит свежие посты из каналов",
                                R.drawable.msg_retry, ColgramMenuChrome.COLOR_EMERALD, true);
                    } else if (position == newsHiddenChannelsRow) {
                        int added = org.colgram.core.ColgramNewsConfig.getAddedChannels(mContext).size();
                        int hidden = org.colgram.core.ColgramNewsConfig.getHiddenChannels(mContext).size();
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Вернуть скрытые каналы",
                                "В «Добавлены»: " + added + " · скрыто: " + hidden,
                                R.drawable.msg_unmute, ColgramMenuChrome.COLOR_AMBER, true);
                    } else if (position == newsClearBookmarksRow) {
                        int saved = org.colgram.core.ColgramNewsConfig.getBookmarkedKeys(mContext).size();
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Очистить закладки ленты",
                                "Сохранено в закладках: " + saved,
                                R.drawable.msg_delete, ColgramMenuChrome.COLOR_ROSE, false);
                    } else if (guidesListStartRow >= 0 && position >= guidesListStartRow && position < guidesListEndRow) {
                        java.util.List<ColgramGuideSheet.GuideSpec> all = ColgramGuideSheet.getAllGuides();
                        int idx = position - guidesListStartRow;
                        if (idx >= 0 && idx < all.size()) {
                            ColgramGuideSheet.GuideSpec g = all.get(idx);
                            boolean seen = ColgramGuideSheet.hasSeenGuide(mContext, g.id);
                            String sub = (seen ? "Пройден · " : "") + g.shortSummary;
                            ColgramMenuChrome.applyDetailIcon(detailCell, g.title, sub,
                                    g.iconRes, g.accentColor, true);
                        }
                    } else if (position == guidesResetRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Сбросить прогресс гайдов",
                                "Снять отметки «Пройден» со всех инструкций",
                                R.drawable.msg_reset, ColgramMenuChrome.COLOR_SLATE, false);
                    } else if (position == aboutVersionRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Colgram Client",
                                "Версия " + org.telegram.messenger.BuildVars.BUILD_VERSION_STRING
                                        + " · " + (ColgramBuildFlags.KOLITI_ENABLED ? "Сборка Koliti AI" : "Стандартная сборка"),
                                R.drawable.outline_shield_check, ColgramMenuChrome.COLOR_EMERALD, true);
                    } else if (position == aboutChangelogRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Что нового в Colgram",
                                "Список исправлений и улучшений текущего релиза",
                                R.drawable.msg_info, ColgramMenuChrome.COLOR_BLUE, true);
                    } else if (position == aboutDiagnosticsRow) {
                        ColgramMenuChrome.applyDetailIcon(detailCell, "Экспорт диагностики (без личных данных)",
                                "Скопировать безопасный технический отчёт о состоянии сети, темы и кэша",
                                R.drawable.msg_copy, ColgramMenuChrome.COLOR_TEAL, false);
                    }
                    break;
                }
                case 4: {
                    TextInfoPrivacyCell statusCell = (TextInfoPrivacyCell) holder.itemView;
                    statusCell.setText(isAndroidVpnActive()
                            ? dpiStatusLine()
                            : ("Локальный слой всегда включён\n" + dpiStatusLine()));
                    break;
                }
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
                new Class[]{TextSettingsCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextSettingsCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteValueText));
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
                new Class[]{ColgramMenuChrome.HeroBannerCell.class, ColgramUiKit.LiveTelemetryCardView.class, ColgramUiKit.KolitiTipBannerCell.class}, null, null, () -> {
            ColgramMenuChrome.styleActionBar(actionBar);
            if (fragmentView != null) {
                fragmentView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
            }
            if (listView != null) {
                listView.invalidate();
                for (int i = 0; i < listView.getChildCount(); i++) {
                    View ch = listView.getChildAt(i);
                    if (ch instanceof ColgramMenuChrome.HeroBannerCell) {
                        ((ColgramMenuChrome.HeroBannerCell) ch).updateTheme();
                    } else if (ch instanceof ColgramUiKit.LiveTelemetryCardView) {
                        ((ColgramUiKit.LiveTelemetryCardView) ch).bindTheme();
                    } else if (ch instanceof ColgramUiKit.KolitiTipBannerCell) {
                        ((ColgramUiKit.KolitiTipBannerCell) ch).updateTheme();
                    }
                }
            }
            safeNotifyDataSetChanged();
        }, Theme.key_windowBackgroundWhite));
        return list;
    }
}

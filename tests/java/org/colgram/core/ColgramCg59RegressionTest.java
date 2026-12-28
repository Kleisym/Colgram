package org.colgram.core;

import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueTlsDialer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM regression suite for CG59 (UI animator &amp; RecyclerView crash hardening,
 * back-navigation parent-detach hardening, WARP V2 / external-VPN / MasqueH2Engine
 * coordination, V2 proxy-probe diet, DPI cache &amp; log rate-limit, and ColgramVpnService
 * lock decoupling):
 * 1) Animator cancel local-capture pattern across all CG59-hardened templates.
 * 2) RecyclerView safe-notify guards in ColgramVersionsActivity &amp; ColgramSettingsActivity.
 * 3) ColgramSettingsActivity NET_STATE_DELIM, directConnectionRow refresh, own-VPN exclusion,
 *    and startWarpTunnel local-DPI preservation.
 * 4) ColgramProxyManager classifyVpnOwnerUid, isOwnWarpVpnActuallyOwned, tgnetDiscardStaleConnections,
 *    V2 overlay watchdog, disableProxy LOCAL_BASE preservation, V2 probe/sweep suppression,
 *    and publishPoolToStockInternal 2s dedup.
 * 5) ColgramMasqueVpnService &amp; ColgramWarpMasqueTunnel ACTION_STOP dedup, everPromotedInCycle +
 *    cleanupScheduled guard, own-UID VPN exclusion, and autonomous reconnect callback.
 * 6) MasqueH2Engine fast 0x04 on SOCKS5 UDP ASSOCIATE while suspended and self-wake from idle
 *    wedged CONNECTING when unsuspended.
 * 7) ColgramDpiBypass 1s cache before reflection &amp; DESYNC_OK rate-limit, plus ColgramVpnService
 *    LIFECYCLE_LOCK + ControlSnapshot decoupling.
 * 8) backnav_patches.py &amp; bypass_bg_patches.py CG59 patch markers.
 */
public final class ColgramCg59RegressionTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg59RegressionTest FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        boolean savedV2 = ColgramConfig.isNetPulseMobileV2Enabled();
        try {
            testAnimatorCancelLocalCaptureContracts();
            testRecyclerViewSafeNotifyGuards();
            testColgramSettingsActivityNetworkAndWarpContracts();
            testColgramProxyManagerCg59BehaviorAndContracts();
            testMasqueVpnServiceAndWarpTunnelContracts();
            testMasqueH2EngineUdpAssociateFailFastAndIdleSelfWake();
            testColgramDpiBypassAndColgramVpnServiceContracts();
            testBacknavAndBypassBgPatchMarkers();
        } finally {
            ColgramConfig.setNetPulseMobileV2Enabled(savedV2);
            MasqueH2Engine.resetStateForTest();
            ColgramWarpMasqueTunnel.resetForTest();
            ColgramProxyManager.clearOwnWarpVpnStopping();
            ColgramRouteControl.WARP_GATE.cancel();
            MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
            ColgramDpiBypass.invalidateOverlayVpnCache();
        }
        System.out.println("ColgramCg59RegressionTest PASSED (" + checks + " checks)");
    }

    private static void testAnimatorCancelLocalCaptureContracts() throws Exception {
        String[] hardenedTemplates = {
                "scripts/templates/ColgramBroadcastActivity.java",
                "scripts/templates/ColgramGuideStageView.java",
                "scripts/templates/ColgramIntroArtView.java",
                "scripts/templates/ColgramMenuChrome.java",
                "scripts/templates/ColgramSettingsActivity.java",
                "scripts/templates/ColgramSpotlightOverlay.java",
                "scripts/templates/ColgramUiKit.java",
                "scripts/templates/ColgramVersionsActivity.java"
        };
        Pattern unsafeCancelThenRemoveUpdate = Pattern.compile(
                "\\b([A-Za-z_][A-Za-z0-9_]*)\\.cancel\\(\\);\\s*\\1\\.removeAllUpdateListeners\\(\\);");
        Pattern unsafeCancelThenRemoveListeners = Pattern.compile(
                "\\b([A-Za-z_][A-Za-z0-9_]*)\\.cancel\\(\\);\\s*\\1\\.removeAllListeners\\(\\);");

        for (String rel : hardenedTemplates) {
            String src = readText(rel);
            Matcher m1 = unsafeCancelThenRemoveUpdate.matcher(src);
            check(!m1.find(), rel + " must not contain unsafe field.cancel(); field.removeAllUpdateListeners();");
            Matcher m2 = unsafeCancelThenRemoveListeners.matcher(src);
            check(!m2.find(), rel + " must not contain unsafe field.cancel(); field.removeAllListeners();");
        }

        // Verify explicit local-capture-null-remove-cancel in each animator-bearing template.
        assertLocalCaptureCancel(
                sliceBetween(readText("scripts/templates/ColgramBroadcastActivity.java"),
                        "private void stopAnim()", "pulsePhase = 0f;"),
                "ValueAnimator a = pulseAnim;", "pulseAnim = null;",
                "ColgramBroadcastActivity.stopAnim");

        assertLocalCaptureCancel(
                sliceBetween(readText("scripts/templates/ColgramGuideStageView.java"),
                        "private void cancelAnimator()", "protected void onAttachedToWindow()"),
                "ValueAnimator a = cycleAnimator;", "cycleAnimator = null;",
                "ColgramGuideStageView.cancelAnimator");

        assertLocalCaptureCancel(
                sliceBetween(readText("scripts/templates/ColgramIntroArtView.java"),
                        "private void cancelEntryAnimation()", "protected void onAttachedToWindow()"),
                "ValueAnimator a = entryAnimator;", "entryAnimator = null;",
                "ColgramIntroArtView.cancelEntryAnimation");

        String chromeSrc = readText("scripts/templates/ColgramMenuChrome.java");
        String heroSrc = chromeSrc.substring(chromeSrc.indexOf("public static final class HeroBannerCell"));
        String heroDetach = sliceBetween(heroSrc,
                "protected void onDetachedFromWindow()",
                "protected void onWindowVisibilityChanged(");
        assertLocalCaptureCancel(heroDetach, "ValueAnimator a = sheenAnim;", "sheenAnim = null;",
                "HeroBannerCell.onDetachedFromWindow(sheenAnim)");
        assertLocalCaptureCancel(heroDetach, "ValueAnimator a = waveAnim;", "waveAnim = null;",
                "HeroBannerCell.onDetachedFromWindow(waveAnim)");
        assertLocalCaptureCancel(heroDetach, "ValueAnimator a = livePulseAnim;", "livePulseAnim = null;",
                "HeroBannerCell.onDetachedFromWindow(livePulseAnim)");
        assertLocalCaptureCancel(heroDetach, "ValueAnimator a = rippleAnim;", "rippleAnim = null;",
                "HeroBannerCell.onDetachedFromWindow(rippleAnim)");
        check(heroSrc.contains("if (sheenAnim != animation)") && heroSrc.contains("if (livePulseAnim == animation)"),
                "HeroBannerCell animator callbacks must guard animation identity before clearing field");

        String spotlightSrc = readText("scripts/templates/ColgramSpotlightOverlay.java");
        check(spotlightSrc.contains("animate().setListener(null).cancel();"),
                "ColgramSpotlightOverlay must clear ViewPropertyAnimator listener before cancel");
        assertLocalCaptureCancel(
                sliceBetween(spotlightSrc, "private void stopPulseAnimator()", "private void "),
                "ValueAnimator a = pulseAnimator;", "pulseAnimator = null;",
                "ColgramSpotlightOverlay.stopPulseAnimator");
        assertLocalCaptureCancel(spotlightSrc, "ValueAnimator a = morphAnimator;", "morphAnimator = null;",
                "ColgramSpotlightOverlay(morphAnimator)");

        String uiKitSrc = readText("scripts/templates/ColgramUiKit.java");
        check(uiKitSrc.contains("card.animate().setListener(null).cancel();"),
                "ColgramUiKit must clear card ViewPropertyAnimator listener before cancel");
        assertLocalCaptureCancel(uiKitSrc, "ObjectAnimator a = fractionAnim;", "fractionAnim = null;",
                "ColgramUiKit(fractionAnim)");
        assertLocalCaptureCancel(uiKitSrc, "ValueAnimator a = shimmerAnim;", "shimmerAnim = null;",
                "ColgramUiKit(shimmerAnim)");
        String shieldSrc = sliceBetween(uiKitSrc,
                "public static final class BypassShieldPulseView",
                "public static final class LiveTelemetryCardView");
        assertLocalCaptureCancel(
                sliceBetween(shieldSrc, "public void stopAnimations()", "pulsePhase = 0f;"),
                "ValueAnimator a = pulseAnim;", "pulseAnim = null;",
                "ColgramUiKit.BypassShieldPulseView.stopAnimations");
        String springsBlock = sliceBetween(uiKitSrc, "void cancelEnterSprings()", "HudCardView(");
        check(springsBlock.contains("SpringAnimation s = enterTy;")
                        && springsBlock.contains("enterTy = null;")
                        && springsBlock.contains("SpringAnimation s = enterSx;")
                        && springsBlock.contains("enterSx = null;")
                        && springsBlock.contains("SpringAnimation s = enterSy;")
                        && springsBlock.contains("enterSy = null;"),
                "ColgramUiKit.cancelEnterSprings must local-capture & null enterTy/enterSx/enterSy before cancel");

        String versionsSrc = readText("scripts/templates/ColgramVersionsActivity.java");
        assertLocalCaptureCancel(
                sliceBetween(versionsSrc, "private void stopRefreshSpinAnim()", "if (refreshMenuItem != null)"),
                "ObjectAnimator a = refreshSpinAnim;", "refreshSpinAnim = null;",
                "ColgramVersionsActivity.stopRefreshSpinAnim");
    }

    private static void assertLocalCaptureCancel(String block, String captureStmt, String nullStmt, String label) {
        int cIdx = block.indexOf(captureStmt);
        int nIdx = block.indexOf(nullStmt, cIdx >= 0 ? cIdx : 0);
        int ruIdx = block.indexOf("a.removeAllUpdateListeners();", nIdx >= 0 ? nIdx : 0);
        int rlIdx = block.indexOf("a.removeAllListeners();", ruIdx >= 0 ? ruIdx : 0);
        int cancelIdx = block.indexOf("a.cancel();", rlIdx >= 0 ? rlIdx : 0);
        check(cIdx >= 0 && nIdx > cIdx && ruIdx > nIdx && rlIdx > ruIdx && cancelIdx > rlIdx,
                label + " must follow capture -> null -> removeAllUpdateListeners -> removeAllListeners -> cancel");
    }

    private static void testRecyclerViewSafeNotifyGuards() throws Exception {
        String versionsSrc = readText("scripts/templates/ColgramVersionsActivity.java");
        check(versionsSrc.contains("private boolean isListBusy()")
                        && versionsSrc.contains("listView.isComputingLayout()")
                        && versionsSrc.contains("RecyclerView.SCROLL_STATE_IDLE"),
                "ColgramVersionsActivity must guard list updates with isComputingLayout() & SCROLL_STATE_IDLE");
        check(versionsSrc.contains("private boolean pendingRebuildRows = false;")
                        && versionsSrc.contains("private boolean pendingNotifyAll = false;")
                        && versionsSrc.contains("flushPendingListUpdates")
                        && versionsSrc.contains("listView.addOnScrollListener(new RecyclerView.OnScrollListener()"),
                "ColgramVersionsActivity must coalesce & flush deferred list updates on scroll idle");
        String versionsDestroy = sliceBetween(versionsSrc,
                "public void onFragmentDestroy()",
                "super.onFragmentDestroy();");
        check(versionsDestroy.contains("destroyed = true;")
                        && versionsDestroy.contains("pendingRebuildRows = false;")
                        && versionsDestroy.contains("pendingNotifyAll = false;")
                        && versionsDestroy.contains("listView.removeCallbacks(flushPendingListUpdates);"),
                "ColgramVersionsActivity.onFragmentDestroy must clear pending flags and callbacks");
        String rebuildBlock = sliceBetween(versionsSrc,
                "private void rebuildRows()",
                "rows.clear();");
        check(rebuildBlock.contains("if (destroyed || isFinishing())")
                        && rebuildBlock.contains("if (isListBusy())")
                        && rebuildBlock.contains("pendingRebuildRows = true;"),
                "ColgramVersionsActivity.rebuildRows must defer BEFORE mutating rows");
        check(versionsSrc.contains("private void safeNotifyDataSetChanged()")
                        && countOccurrences(versionsSrc, "safeNotifyDataSetChanged();") >= 2,
                "ColgramVersionsActivity must route notifyDataSetChanged through safeNotifyDataSetChanged()");

        String settingsSrc = readText("scripts/templates/ColgramSettingsActivity.java");
        check(settingsSrc.contains("private boolean destroyed;")
                        && settingsSrc.contains("private boolean isListBusy()")
                        && settingsSrc.contains("listView.isComputingLayout()")
                        && settingsSrc.contains("RecyclerView.SCROLL_STATE_IDLE")
                        && settingsSrc.contains("flushPendingNotifications")
                        && settingsSrc.contains("listView.addOnScrollListener(new RecyclerView.OnScrollListener()"),
                "ColgramSettingsActivity must guard RecyclerView notifications with isListBusy() & scroll-idle flush");
        check(settingsSrc.contains("private void safeNotifyDataSetChanged()")
                        && settingsSrc.contains("private void safeNotifyItemChanged(int position)")
                        && settingsSrc.contains("private void safeNotifyItemRangeChanged(int positionStart, int itemCount)"),
                "ColgramSettingsActivity must define safeNotifyDataSetChanged/ItemChanged/ItemRangeChanged");
        String settingsDestroy = sliceBetween(settingsSrc,
                "public void onFragmentDestroy()",
                "super.onFragmentDestroy();");
        check(settingsDestroy.contains("destroyed = true;")
                        && settingsDestroy.contains("pendingNotifyAll = false;")
                        && settingsDestroy.contains("pendingNotifyRows.clear();")
                        && settingsDestroy.contains("listView.removeCallbacks(flushPendingNotifications);"),
                "ColgramSettingsActivity.onFragmentDestroy must set destroyed=true and clear pending notifications");
        String refreshSettingsBlock = sliceBetween(settingsSrc,
                "private void refreshSettings()",
                "private void showSettingsBackupDialog()");
        check(refreshSettingsBlock.contains("if (destroyed || isFinishing() || listAdapter == null || getParentActivity() == null) return;")
                        && refreshSettingsBlock.contains("safeNotifyItemRangeChanged(0, rowCount);"),
                "ColgramSettingsActivity.refreshSettings must guard destroyed and call safeNotifyItemRangeChanged");
        String onResumeBlock = sliceBetween(settingsSrc,
                "public void onResume()",
                "public void onPause()");
        check(onResumeBlock.contains("if (isListBusy())")
                        && onResumeBlock.contains("pendingNotifyAll = true;"),
                "ColgramSettingsActivity.onResume must defer notifications when RecyclerView is busy");
    }

    private static void testColgramSettingsActivityNetworkAndWarpContracts() throws Exception {
        String settingsSrc = readText("scripts/templates/ColgramSettingsActivity.java");

        // 1) NET_STATE_DELIM = "\u0001" instead of "|".
        check(settingsSrc.contains("private static final String NET_STATE_DELIM = \"\\u0001\";"),
                "ColgramSettingsActivity must define NET_STATE_DELIM = \"\\u0001\"");
        String buildNetState = sliceBetween(settingsSrc,
                "private String buildVisibleNetworkState()",
                "private static final long NETWORK_STATE_POLL_INTERVAL_MS");
        check(buildNetState.contains("+ NET_STATE_DELIM +")
                        && buildNetState.contains("netStateSnapActive = true;")
                        && buildNetState.contains("finally {")
                        && buildNetState.contains("netStateSnapActive = false;"),
                "buildVisibleNetworkState must join fields with NET_STATE_DELIM and snapshot systemDpi state in try/finally");

        String pollBlock = sliceBetween(settingsSrc,
                "String state = buildVisibleNetworkState();",
                "private int networkHeaderRow;");
        check(pollBlock.contains("lastVisibleNetworkState.split(NET_STATE_DELIM, -1)")
                        && pollBlock.contains("state.split(NET_STATE_DELIM, -1)")
                        && !pollBlock.contains("split(\"\\\\|\", -1)"),
                "refreshVisibleNetworkState must split on NET_STATE_DELIM (not literal pipe)");

        // 2) directConnectionRow refreshes on warpChanged & subChanged as well as proxyChanged/dpiChanged.
        check(pollBlock.contains("(proxyChanged || dpiChanged || warpChanged || subChanged) && directConnectionRow >= 0"),
                "directConnectionRow must refresh on warpChanged and subChanged");
        check(settingsSrc.contains("boolean ownWarpUp = ColgramConfig.isWarpEnabled() && org.colgram.core.ColgramWarpTunnel.isUp();")
                        && settingsSrc.contains(": ownWarpUp ? \"активен встроенный WARP\""),
                "directConnectionRow must display built-in WARP status when own WARP is UP");

        // 3) isAndroidVpnActive() excludes own WARP and API 30+ ownerUid == myUid(), failing closed on ownerUid <= 0.
        String vpnActiveBlock = sliceBetween(settingsSrc,
                "private boolean isAndroidVpnActive()",
                "private void showWarpRelayDialog()");
        check(vpnActiveBlock.contains("org.colgram.core.ColgramWarpTunnel.isUp()"),
                "isAndroidVpnActive must exclude ColgramWarpTunnel.isUp()");
        check(vpnActiveBlock.contains("android.os.Build.VERSION.SDK_INT >= 30")
                        && vpnActiveBlock.contains("int ownerUid = caps.getOwnerUid();")
                        && vpnActiveBlock.contains("if (ownerUid == android.os.Process.myUid())")
                        && vpnActiveBlock.contains("if (ownerUid > 0)")
                        && vpnActiveBlock.contains("ColgramDpiBypass.activeSystemDpiVpn() != null")
                        && vpnActiveBlock.contains("return true;"),
                "isAndroidVpnActive must exclude own UID via API 30+ getOwnerUid() and fail closed when ownerUid <= 0");

        // 4) startWarpTunnel skips disableProxy on local DPI route.
        String startWarpBlock = sliceBetween(settingsSrc,
                "private void startWarpTunnel()",
                "completeWarpAttempt(token, context, error);");
        check(startWarpBlock.contains("ColgramProxyManager.ProxyItem currentRoute = ColgramProxyManager.getCurrentActiveProxy();")
                        && startWarpBlock.contains("if (currentRoute != null && !currentRoute.isLocalDpi())")
                        && (startWarpBlock.contains("ColgramProxyManager.disableProxySync(context);")
                                || startWarpBlock.contains("ColgramProxyManager.disableProxy(context);")),
                "startWarpTunnel must skip disableProxy when current route is already local DPI");
    }

    private static void testColgramProxyManagerCg59BehaviorAndContracts() throws Exception {
        // --- Behavioral pure-JVM checks ---
        Method classifyM = ColgramProxyManager.class.getDeclaredMethod(
                "classifyVpnOwnerUid", android.net.NetworkCapabilities.class);
        classifyM.setAccessible(true);
        check(Integer.valueOf(0).equals(classifyM.invoke(null, new Object[]{null})),
                "classifyVpnOwnerUid(null) must return 0 safely on JVM");

        // tgnetDiscardStaleConnections must execute cleanly on JVM when ConnectionsManager is absent.
        ColgramProxyManager.tgnetDiscardStaleConnections("cg59-jvm-test");

        // isOwnWarpVpnActuallyOwned(null) across idle, STARTING, RECONNECTING, WARP_GATE pending, and stopping grace.
        Method ownedM = ColgramProxyManager.class.getDeclaredMethod(
                "isOwnWarpVpnActuallyOwned", android.content.Context.class);
        ownedM.setAccessible(true);

        ColgramWarpMasqueTunnel.resetForTest();
        ColgramProxyManager.clearOwnWarpVpnStopping();
        ColgramRouteControl.WARP_GATE.cancel();
        check(Boolean.FALSE.equals(ownedM.invoke(null, new Object[]{null})),
                "isOwnWarpVpnActuallyOwned must be false when WARP is idle");

        ColgramWarpMasqueTunnel.setTestClockAndLiveness(10_000L, true, true);
        ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.STARTING, 9_900L, 1234, null, null);
        check(Boolean.TRUE.equals(ownedM.invoke(null, new Object[]{null})),
                "isOwnWarpVpnActuallyOwned must be true while WARP MASQUE is STARTING");

        ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.RECONNECTING, 9_950L, 1234, null, null);
        check(Boolean.TRUE.equals(ownedM.invoke(null, new Object[]{null})),
                "isOwnWarpVpnActuallyOwned must be true while WARP MASQUE is RECONNECTING");
        ColgramWarpMasqueTunnel.resetForTest();

        long gateToken = ColgramRouteControl.WARP_GATE.begin();
        try {
            check(Boolean.TRUE.equals(ownedM.invoke(null, new Object[]{null})),
                    "isOwnWarpVpnActuallyOwned must be true while WARP_GATE is pending");
        } finally {
            ColgramRouteControl.WARP_GATE.finish(gateToken);
        }
        check(Boolean.FALSE.equals(ownedM.invoke(null, new Object[]{null})),
                "isOwnWarpVpnActuallyOwned must return false after WARP_GATE finishes");

        ColgramProxyManager.markOwnWarpVpnStopping();
        try {
            check(Boolean.TRUE.equals(ownedM.invoke(null, new Object[]{null})),
                    "isOwnWarpVpnActuallyOwned must be true during own-WARP stopping grace");
        } finally {
            ColgramProxyManager.clearOwnWarpVpnStopping();
        }
        check(Boolean.FALSE.equals(ownedM.invoke(null, new Object[]{null})),
                "isOwnWarpVpnActuallyOwned must return false after stopping grace is cleared");

        // V2 behavioral suppression of direct probe, mimic, and block-type probe.
        ColgramConfig.setNetPulseMobileV2Enabled(true);
        Method tdrM = ColgramProxyManager.class.getDeclaredMethod("telegramDirectlyReachable");
        tdrM.setAccessible(true);
        check(Boolean.FALSE.equals(tdrM.invoke(null)),
                "telegramDirectlyReachable() must return false immediately under NetPulse V2");

        Method mimicM = ColgramProxyManager.class.getDeclaredMethod(
                "tryMimicFront", ColgramProxyManager.ProxyItem.class);
        mimicM.setAccessible(true);
        check(Boolean.FALSE.equals(mimicM.invoke(null, new Object[]{null})),
                "tryMimicFront must return false immediately under NetPulse V2");

        String desc = ColgramProxyManager.describeBlockType();
        check(desc != null && (desc.contains("WARP") || desc.contains("MASQUE")),
                "describeBlockType() under V2 must return WARP/MASQUE description without probing, got: " + desc);

        // --- Source invariants ---
        String pmSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java");

        // classifyVpnOwnerUid wired into isOwnSystemDpiVpn, isThirdPartyVpnCaps, hasSystemVpn.
        String classifyBlock = sliceBetween(pmSrc,
                "private static int classifyVpnOwnerUid(",
                "private static boolean isOwnWarpVpnActuallyOwned(");
        check(classifyBlock.contains("android.os.Build.VERSION.SDK_INT >= 30")
                        && classifyBlock.contains("caps.getOwnerUid()")
                        && classifyBlock.contains("ownerUid == android.os.Process.myUid() ? 1 : -1"),
                "classifyVpnOwnerUid must distinguish own UID (+1) vs third-party UID (-1) on API 30+");
        check(countOccurrences(pmSrc, "classifyVpnOwnerUid(") >= 4,
                "classifyVpnOwnerUid must be called by isOwnSystemDpiVpn, isThirdPartyVpnCaps, and hasSystemVpn");

        // isOwnWarpVpnActuallyOwned covers starting/reconnecting/stopping.
        String ownedBlock = sliceBetween(pmSrc,
                "private static boolean isOwnWarpVpnActuallyOwned(",
                "private static boolean isOwnSystemDpiVpn(");
        check(ownedBlock.contains("ColgramWarpMasqueTunnel.isStartingOrReconnecting()")
                        && ownedBlock.contains("ColgramRouteControl.WARP_GATE.isPending()")
                        && ownedBlock.contains("if (stopping) {\n            return true;\n        }"),
                "isOwnWarpVpnActuallyOwned must cover starting, reconnecting, WARP_GATE pending, and stopping grace");

        // tgnetDiscardStaleConnections reflection & invocations across V2 overlay/VPN transitions & watchdog.
        check(pmSrc.contains("tgCmNativeDiscardConnection = cm.getDeclaredMethod(\"native_discardConnection\", int.class, int.class, int.class)"),
                "ColgramProxyManager must reflect ConnectionsManager.native_discardConnection(int, int, int)");
        check(countOccurrences(pmSrc, "tgnetDiscardStaleConnections(") >= 7,
                "tgnetDiscardStaleConnections must be called across V2 overlay, external-VPN ON/OFF, and watchdog paths");

        // V2 overlay-only watchdog wired into lifecycle.
        check(pmSrc.contains("private static void ensureV2OverlayWatchdogRunning()")
                        && pmSrc.contains("private static void stopV2OverlayWatchdog()")
                        && pmSrc.contains("private static void v2OverlayWatchdogTick()")
                        && countOccurrences(pmSrc, "ensureV2OverlayWatchdogRunning();") >= 4,
                "V2 overlay watchdog must be defined and wired into cold-start, overlay-change, and foreground paths");
        String bgBlock = sliceBetween(pmSrc, "public static void onAppBackgrounded()", "stopBackgroundFeedScraping();");
        check(bgBlock.contains("stopV2OverlayWatchdog();"),
                "onAppBackgrounded must stop V2 overlay watchdog");

        // disableProxy keeps LOCAL_BASE while WARP is starting.
        String disableBlock = sliceBetween(pmSrc,
                "proxySelectionStatus = ColgramConfig.isWarpEnabled() ?",
                "ensureLocalBaseRoute(ctx);");
        check(disableBlock.contains("if (shouldDetachLocalBaseForOverlay(ctx))")
                        && !disableBlock.contains("shouldDetachLocalBaseForOverlay(ctx) || ColgramConfig.isWarpEnabled()"),
                "disableProxy must check shouldDetachLocalBaseForOverlay(ctx) alone without detaching on isWarpEnabled()");

        // V2 public-proxy sweep/mimic/probe storm suppression.
        String ensureCatalogBlock = sliceBetween(pmSrc,
                "public static void ensureCatalogPopulated()",
                "markProxyScreenActive();");
        check(ensureCatalogBlock.contains("if (isNetPulseV2())")
                        && ensureCatalogBlock.contains("hydrateStockProxyListNow();"),
                "ensureCatalogPopulated under V2 must hydrate only without starting scans/probes");
        String checkPoolBlock = sliceBetween(pmSrc,
                "public static void checkPoolNow(boolean force)",
                "checkPoolNow();");
        check(checkPoolBlock.contains("if (isNetPulseV2() && !force) return;"),
                "checkPoolNow(false) must be a no-op under V2");
        String sweepFastBlock = sliceBetween(pmSrc,
                "public static void sweepFast(final Runnable onDone)",
                "if (backgroundProxySelection != null");
        check(sweepFastBlock.contains("if (isNetPulseV2() && !manualCatalogScanRequested)"),
                "sweepFast must short-circuit under V2 unless manualCatalogScanRequested");
        String fastNativeBlock = sliceBetween(pmSrc,
                "private static void startFastNativeChecks()",
                "private static final long ACTIVE_RECHECK_MS");
        check(countOccurrences(fastNativeBlock, "isNetPulseV2() && !manualCatalogScanRequested") >= 2
                        && !fastNativeBlock.contains("!isProxyScreenVisible()"),
                "startFastNativeChecks and fastNativeTick must gate on manualCatalogScanRequested (not proxy screen open)");
        String bgCheckBlock = sliceBetween(pmSrc,
                "private static void scheduleBackgroundProxyCheck(long delayMs)",
                "backgroundProxyScheduledAt = Long.MAX_VALUE;");
        check(countOccurrences(bgCheckBlock, "if (isNetPulseV2() && !manualCatalogScanRequested) return;") >= 2,
                "scheduleBackgroundProxyCheck and runBackgroundProxyCheck must suppress background probes under V2");
        String refreshSourcesBlock = sliceBetween(pmSrc,
                "public static void refreshProxySourcesInBackground(",
                "beginScheduledCatalogCheck(onComplete));");
        check(refreshSourcesBlock.contains("!ColgramConfig.isBuiltinProxyEnabled() || isNetPulseV2()"),
                "refreshProxySourcesInBackground must short-circuit under V2");
        String popSharedBlock = sliceBetween(pmSrc,
                "public static void populateSharedConfigProxies()",
                "mainHandler.post(() -> publishPoolToStock());");
        check(popSharedBlock.contains("if (isNetPulseV2() && !manualCatalogScanRequested && !isProxySelectionPending())"),
                "populateSharedConfigProxies must skip unrequested V2 publishing on local-DPI route");

        // publishPoolToStockInternal 2s dedup window for forceImmediate=true.
        String publishBlock = sliceBetween(pmSrc,
                "private static void publishPoolToStockInternal(boolean forceImmediate)",
                "lastPublishedSignature = signature;");
        check(publishBlock.contains("long dedupWindowMs = forceImmediate ? 2_000L : 10_000L;")
                        && publishBlock.contains("(now - lastPublishedAt) < dedupWindowMs"),
                "publishPoolToStockInternal must deduplicate identical forceImmediate publishes within 2_000L ms");
    }

    private static void testMasqueVpnServiceAndWarpTunnelContracts() throws Exception {
        // --- Behavioral checks on ColgramWarpMasqueTunnel & ColgramWarpTunnel ---
        ColgramWarpMasqueTunnel.resetForTest();
        check(!ColgramWarpMasqueTunnel.isStartingOrUp(),
                "ColgramWarpMasqueTunnel.isStartingOrUp() must be false after reset");
        check(!ColgramWarpTunnel.isStartingOrUp(),
                "ColgramWarpTunnel.isStartingOrUp() must be false after reset");

        ColgramWarpMasqueTunnel.setTestClockAndLiveness(20_000L, true, true);
        ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.STARTING, 19_900L, 2222, null, null);
        check(ColgramWarpMasqueTunnel.isStartingOrUp() && ColgramWarpTunnel.isStartingOrUp(),
                "isStartingOrUp() must be true in STARTING state");

        ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.RECONNECTING, 19_950L, 2222, null, null);
        check(ColgramWarpMasqueTunnel.isStartingOrUp() && ColgramWarpTunnel.isStartingOrUp(),
                "isStartingOrUp() must be true in RECONNECTING state");

        ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.UP, 19_990L, 2222, null, null);
        check(ColgramWarpMasqueTunnel.isStartingOrUp() && ColgramWarpTunnel.isStartingOrUp(),
                "isStartingOrUp() must be true in UP state");
        ColgramWarpMasqueTunnel.resetForTest();

        Field dedupMsF = ColgramWarpMasqueTunnel.class.getDeclaredField("STOP_DISPATCH_DEDUP_MS");
        dedupMsF.setAccessible(true);
        check(dedupMsF.getLong(null) == 1_500L,
                "ColgramWarpMasqueTunnel.STOP_DISPATCH_DEDUP_MS must be 1500L, got " + dedupMsF.getLong(null));

        Method stopOnceM = ColgramWarpMasqueTunnel.class.getDeclaredMethod(
                "dispatchVpnServiceStopOnce", android.content.Context.class, boolean.class);
        stopOnceM.setAccessible(true);
        check(Boolean.FALSE.equals(stopOnceM.invoke(null, null, Boolean.TRUE)),
                "dispatchVpnServiceStopOnce(null, true) must return false cleanly");

        // ColgramMasqueVpnService reflection checks.
        Field everPromotedF = ColgramMasqueVpnService.class.getDeclaredField("everPromotedInCycle");
        check(everPromotedF.getType() == boolean.class,
                "ColgramMasqueVpnService.everPromotedInCycle must be a boolean field");
        Method ownUidM = ColgramMasqueVpnService.class.getDeclaredMethod(
                "isOwnUidVpnCaps", android.net.NetworkCapabilities.class);
        ownUidM.setAccessible(true);
        check(Boolean.FALSE.equals(ownUidM.invoke(null, new Object[]{null})),
                "ColgramMasqueVpnService.isOwnUidVpnCaps(null) must return false safely on JVM");

        // --- Source invariants ---
        String wmtSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramWarpMasqueTunnel.java");
        check(wmtSrc.contains("dispatchVpnServiceStopOnce(ctx, true);")
                        && wmtSrc.contains("dispatchVpnServiceStopOnce(ctx.getApplicationContext(), true);"),
                "ColgramWarpMasqueTunnel must deduplicate ACTION_STOP via dispatchVpnServiceStopOnce in bringDown & cancelPendingStart");
        check(wmtSrc.contains("boolean autonomousReconnectUp = firstUp && done.getCount() == 0L;")
                        && wmtSrc.contains("ColgramProxyManager.onOverlayTransportChanged("),
                "ColgramWarpMasqueTunnel autonomous reconnect->UP must notify ColgramProxyManager.onOverlayTransportChanged");

        String vpnSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java");
        String actionStopBlock = sliceBetween(vpnSrc,
                "if (ACTION_STOP.equals(action))",
                "stopTunnel(); stopSelf(startId); return START_NOT_STICKY;");
        check(actionStopBlock.contains("if (cleanupScheduled.get())")
                        && actionStopBlock.contains("stopForegroundSafe();")
                        && actionStopBlock.contains("stopSelf(startId);")
                        && actionStopBlock.contains("if (!foregroundPromoted && !everPromotedInCycle)"),
                "ACTION_STOP must short-circuit when cleanupScheduled.get() is true and guard foregroundSafe with !everPromotedInCycle");

        String onStartBlock = sliceBetween(vpnSrc,
                "public int onStartCommand(Intent intent, int flags, int startId)",
                "private synchronized void scheduleReconnect(");
        check(countOccurrences(onStartBlock, "!foregroundPromoted && !everPromotedInCycle && !cleanupScheduled.get()") >= 5,
                "all non-STOP early exits in onStartCommand must check !foregroundPromoted && !everPromotedInCycle && !cleanupScheduled.get()");
        check(onStartBlock.contains("everPromotedInCycle = false;"),
                "ACTION_START must reset everPromotedInCycle = false for the new service cycle");

        String fgBlock = sliceBetween(vpnSrc, "private void foregroundSafe(", "public void onTimeout(");
        check(fgBlock.contains("foregroundPromoted = true;") && fgBlock.contains("everPromotedInCycle = true;"),
                "foregroundSafe must set both foregroundPromoted = true and everPromotedInCycle = true");

        String extVpnBlock = sliceBetween(vpnSrc,
                "private static boolean hasActiveExternalVpn(",
                "private static android.net.Network findBestPhysicalNetwork(");
        check(countOccurrences(extVpnBlock, "!isOwnUidVpnCaps(caps)") >= 2,
                "hasActiveExternalVpn must exclude own UID via !isOwnUidVpnCaps(caps) on both active and all networks");
    }

    private static void testMasqueH2EngineUdpAssociateFailFastAndIdleSelfWake() throws Exception {
        MasqueH2Engine.resetStateForTest();
        Field instF = MasqueH2Engine.class.getDeclaredField("INSTANCE");
        Field runningF = MasqueH2Engine.class.getDeclaredField("running");
        Field onlineF = MasqueH2Engine.class.getDeclaredField("online");
        Field stateF = MasqueH2Engine.class.getDeclaredField("state");
        Field dialWorkersF = MasqueH2Engine.class.getDeclaredField("dialWorkers");
        Field slot0DialF = MasqueH2Engine.class.getDeclaredField("slot0DialInFlight");
        Field lastFailF = MasqueH2Engine.class.getDeclaredField("lastCarrierFailMs");
        Field reconnectStepF = MasqueH2Engine.class.getDeclaredField("reconnectStep");
        Field nextReconnectF = MasqueH2Engine.class.getDeclaredField("nextReconnectAtMs");
        Field v6UnreachF = MasqueH2Engine.class.getDeclaredField("v6UnreachableForNetwork");
        Field edgeCursorF = MasqueH2Engine.class.getDeclaredField("edgeCursor");
        Field suspWarpF = MasqueH2Engine.class.getDeclaredField("suspendedForWarpTun");
        Field suspExtF = MasqueH2Engine.class.getDeclaredField("suspendedForExternalVpn");
        for (Field f : new Field[]{instF, runningF, onlineF, stateF, dialWorkersF, slot0DialF,
                lastFailF, reconnectStepF, nextReconnectF, v6UnreachF, edgeCursorF, suspWarpF, suspExtF}) {
            f.setAccessible(true);
        }
        Object engine = instF.get(null);

        // 1) Fast SOCKS5 0x04 on CMD=0x03 (UDP ASSOCIATE) while suspended (external VPN & WARP TUN).
        MasqueH2Engine.setSuspendedForExternalVpn(true);
        check(MasqueH2Engine.start(null, 0), "MasqueH2Engine must bind loopback SOCKS5 for UDP ASSOCIATE test");
        int port = MasqueH2Engine.activePort();
        check(port > 0, "MasqueH2Engine boundPort must be > 0");
        try {
            long[] elapsed = new long[1];
            int repExtV4 = performSocks5UdpAssociate(port, false, elapsed);
            check(repExtV4 == 0x04,
                    "UDP ASSOCIATE (IPv4) under suspendedForExternalVpn must reply 0x04, got " + repExtV4);
            check(elapsed[0] < 1_000L,
                    "UDP ASSOCIATE fail-fast under suspendedForExternalVpn must finish <1000ms, took " + elapsed[0] + "ms");

            MasqueH2Engine.setSuspendedForWarpTun(true);
            MasqueH2Engine.setSuspendedForExternalVpn(false);
            int repWarpV4 = performSocks5UdpAssociate(port, false, elapsed);
            check(repWarpV4 == 0x04,
                    "UDP ASSOCIATE (IPv4) under suspendedForWarpTun must reply 0x04, got " + repWarpV4);
            check(elapsed[0] < 1_000L,
                    "UDP ASSOCIATE fail-fast under suspendedForWarpTun must finish <1000ms, took " + elapsed[0] + "ms");

            int repWarpV6 = performSocks5UdpAssociate(port, true, elapsed);
            check(repWarpV6 == 0x04,
                    "UDP ASSOCIATE (IPv6) under suspendedForWarpTun must reply 0x04, got " + repWarpV6);
            check(elapsed[0] < 1_000L,
                    "UDP ASSOCIATE (IPv6) fail-fast under suspendedForWarpTun must finish <1000ms, took " + elapsed[0] + "ms");
        } finally {
            MasqueH2Engine.stop();
            MasqueH2Engine.resetStateForTest();
        }

        // 2) Self-wake from idle wedged State.CONNECTING when unsuspended (even if flag was already false).
        runningF.setBoolean(engine, true);
        onlineF.setBoolean(engine, true);
        stateF.set(engine, MasqueH2Engine.State.CONNECTING);
        dialWorkersF.set(engine, null);
        slot0DialF.setBoolean(engine, false);
        suspWarpF.setBoolean(engine, false);
        suspExtF.setBoolean(engine, false);
        lastFailF.setLong(engine, 12_345L);
        reconnectStepF.setInt(engine, 4);
        nextReconnectF.setLong(engine, System.currentTimeMillis() + 60_000L);
        v6UnreachF.setBoolean(engine, true);
        edgeCursorF.setInt(engine, 0);

        MasqueH2Engine.setSuspendedForWarpTun(false);
        check(lastFailF.getLong(engine) == 0L
                        && reconnectStepF.getInt(engine) == 0
                        && nextReconnectF.getLong(engine) == 0L
                        && !v6UnreachF.getBoolean(engine),
                "setSuspendedForWarpTun(false) must reset backoff when idle-wedged in State.CONNECTING");
        check(edgeCursorF.getInt(engine) == 1 && !slot0DialF.getBoolean(engine),
                "setSuspendedForWarpTun(false) must self-wake via handleWakePulse -> triggerSlot0DialIfNeeded");

        // Same self-wake check via setSuspendedForExternalVpn(false) when already false.
        lastFailF.setLong(engine, 23_456L);
        reconnectStepF.setInt(engine, 3);
        nextReconnectF.setLong(engine, System.currentTimeMillis() + 60_000L);
        v6UnreachF.setBoolean(engine, true);
        MasqueH2Engine.setSuspendedForExternalVpn(false);
        check(lastFailF.getLong(engine) == 0L
                        && reconnectStepF.getInt(engine) == 0
                        && nextReconnectF.getLong(engine) == 0L
                        && !v6UnreachF.getBoolean(engine),
                "setSuspendedForExternalVpn(false) must reset backoff when idle-wedged in State.CONNECTING");
        check(edgeCursorF.getInt(engine) == 2 && !slot0DialF.getBoolean(engine),
                "setSuspendedForExternalVpn(false) must self-wake via handleWakePulse -> triggerSlot0DialIfNeeded");

        // Must NOT self-wake if the other suspend flag is still true.
        suspExtF.setBoolean(engine, true);
        reconnectStepF.setInt(engine, 5);
        MasqueH2Engine.setSuspendedForWarpTun(false);
        check(edgeCursorF.getInt(engine) == 2 && reconnectStepF.getInt(engine) == 5,
                "setSuspendedForWarpTun(false) must NOT self-wake while suspendedForExternalVpn is still true");
        MasqueH2Engine.resetStateForTest();

        String h2Src = readText("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Engine.java");
        check(h2Src.contains("safeLog(\"suspendedForWarpTun=\" + suspended")
                        && h2Src.contains("safeLog(\"suspendedForExternalVpn=\" + suspended"),
                "MasqueH2Engine must log suspend/unsuspend transitions for both WARP TUN and external VPN");
    }

    private static int performSocks5UdpAssociate(int port, boolean ipv6, long[] elapsedMsOut) throws IOException {
        long t0 = System.nanoTime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 1_000);
            s.setSoTimeout(2_000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();

            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();
            byte[] methodSel = readExact(in, 2);
            check(methodSel[0] == 0x05 && methodSel[1] == 0x00,
                    "SOCKS5 greeting must select NO_AUTH");

            if (ipv6) {
                byte[] req = new byte[4 + 16 + 2];
                req[0] = 0x05;
                req[1] = 0x03; // UDP ASSOCIATE
                req[2] = 0x00;
                req[3] = 0x04; // IPv6 :: : 0
                out.write(req);
            } else {
                out.write(new byte[]{
                        0x05, 0x03, 0x00, 0x01,
                        0, 0, 0, 0,
                        0, 0
                });
            }
            out.flush();
            byte[] rep = readExact(in, 10);
            check(rep[0] == 0x05, "SOCKS5 UDP ASSOCIATE reply must start with VER=5");
            elapsedMsOut[0] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            return rep[1] & 0xFF;
        }
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new IOException("Unexpected EOF after " + off + "/" + len + " bytes");
            }
            off += n;
        }
        return buf;
    }

    private static void testColgramDpiBypassAndColgramVpnServiceContracts() throws Exception {
        // --- 1) ColgramDpiBypass: DESYNC_OK fast rate-limit behavioral check ---
        Field intervalF = ColgramDpiBypass.class.getDeclaredField("DESYNC_OK_FAST_LOG_INTERVAL_MS");
        Field mapF = ColgramDpiBypass.class.getDeclaredField("desyncOkFastLastLogAt");
        intervalF.setAccessible(true);
        mapF.setAccessible(true);
        check(intervalF.getLong(null) == 60_000L,
                "DESYNC_OK_FAST_LOG_INTERVAL_MS must be 60000L, got " + intervalF.getLong(null));

        Method shouldLogM = ColgramDpiBypass.class.getDeclaredMethod(
                "shouldLogDesyncOkFast", String.class, long.class);
        shouldLogM.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Long> logMap = (Map<String, Long>) mapF.get(null);
        logMap.clear();
        try {
            check(Boolean.FALSE.equals(shouldLogM.invoke(null, null, 10_000L)),
                    "shouldLogDesyncOkFast(null, ...) must return false");
            check(Boolean.FALSE.equals(shouldLogM.invoke(null, "", 10_000L)),
                    "shouldLogDesyncOkFast(\"\", ...) must return false");
            check(Boolean.TRUE.equals(shouldLogM.invoke(null, "149.154.167.50:443", 10_000L)),
                    "first DESYNC_OK log for a host must be allowed");
            check(Boolean.FALSE.equals(shouldLogM.invoke(null, "149.154.167.50:443", 10_500L)),
                    "repeat DESYNC_OK log within 500ms must be suppressed");
            check(Boolean.FALSE.equals(shouldLogM.invoke(null, "149.154.167.50:443", 69_999L)),
                    "repeat DESYNC_OK log at 59999ms must be suppressed");
            check(Boolean.TRUE.equals(shouldLogM.invoke(null, "149.154.167.50:443", 70_000L)),
                    "repeat DESYNC_OK log at 60000ms must be allowed");
            check(Boolean.TRUE.equals(shouldLogM.invoke(null, "149.154.175.50:443", 10_500L)),
                    "distinct host DESYNC_OK log must be allowed independently");
            check(Boolean.TRUE.equals(shouldLogM.invoke(null, "149.154.167.50:443", 5_000L)),
                    "clock rollback (nowMs < prev) must allow logging and re-stamp");
        } finally {
            logMap.clear();
        }

        // --- 2) ColgramDpiBypass: 1s overlay cache before reflection ---
        ColgramWarpMasqueTunnel.resetForTest();
        ColgramDpiBypass.primeOverlayVpnHint(true);
        check(ColgramDpiBypass.isOverlayVpnActive(),
                "isOverlayVpnActive() must return primed true within 1s cache window");
        ColgramDpiBypass.primeOverlayVpnHint(false);
        check(!ColgramDpiBypass.isOverlayVpnActive(),
                "isOverlayVpnActive() must return primed false within 1s cache window");
        ColgramDpiBypass.invalidateOverlayVpnCache();

        String dpiSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java");
        String overlayBlock = sliceBetween(dpiSrc,
                "public static boolean isOverlayVpnActive()",
                "public static void primeOverlayVpnHint(");
        int cacheIdx = overlayBlock.indexOf("if (prevCheck > 0L && now >= prevCheck && (now - prevCheck) < 1000L) return cachedTunUp;");
        int reflectIdx = overlayBlock.indexOf("ColgramCallSocksTunnel.systemDpiStatus(ctx)");
        check(cacheIdx >= 0 && reflectIdx > cacheIdx,
                "ColgramDpiBypass.isOverlayVpnActive must hit 1s cache BEFORE reflective systemDpiStatus(ctx)");
        check(countOccurrences(dpiSrc, "desyncOkFastLastLogAt.clear();") >= 3,
                "desyncOkFastLastLogAt must be cleared across all network-reset paths");
        check(dpiSrc.contains("&& shouldLogDesyncOkFast(hostKey, safeElapsedRealtime())"),
                "systemWide fast DESYNC_OK log must be rate-limited via shouldLogDesyncOkFast");

        // --- 3) ColgramVpnService: LIFECYCLE_LOCK + ControlSnapshot decoupling ---
        String singboxVpnSrc = readText(
                "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java");
        check(singboxVpnSrc.contains("private static final Object LIFECYCLE_LOCK = new Object();")
                        && singboxVpnSrc.contains("private static volatile ControlSnapshot controlSnapshot = new ControlSnapshot(0L, null, \"stopped\");")
                        && singboxVpnSrc.contains("private static final class ControlSnapshot")
                        && singboxVpnSrc.contains("private static void syncControlSnapshotLocked()"),
                "ColgramVpnService must define LIFECYCLE_LOCK, immutable ControlSnapshot, and syncControlSnapshotLocked()");
        check(singboxVpnSrc.contains("public static long startAppProfile(")
                        && !singboxVpnSrc.contains("public static synchronized long startAppProfile(")
                        && singboxVpnSrc.contains("public static void start(Context context, String profilePath)")
                        && !singboxVpnSrc.contains("public static synchronized void start(Context context, String profilePath)")
                        && singboxVpnSrc.contains("public static void stop(Context context)")
                        && !singboxVpnSrc.contains("public static synchronized void stop(Context context)")
                        && singboxVpnSrc.contains("public static void stopProfile(Context context, String profilePath)")
                        && !singboxVpnSrc.contains("public static synchronized void stopProfile(Context context, String profilePath)"),
                "ColgramVpnService lifecycle entrypoints must use LIFECYCLE_LOCK/ControlSnapshot instead of class-monitor synchronized");
        check(countOccurrences(singboxVpnSrc, "synchronized (LIFECYCLE_LOCK)") >= 3,
                "startAppProfile, start, and stop must serialize lifecycle transitions on LIFECYCLE_LOCK");

        String statusBlock = sliceBetween(singboxVpnSrc,
                "public static synchronized String status(String profilePath)",
                "public static synchronized String activeState()");
        check(countOccurrences(statusBlock, "ControlSnapshot snap = controlSnapshot;") >= 2,
                "ColgramVpnService.status overloads must preserve signature and read immutable controlSnapshot");

        String forceStopBlock = sliceBetween(singboxVpnSrc,
                "public static synchronized void forceStopAll(Context context)",
                "public static void notifySystemDpiListenerClosed(");
        check(forceStopBlock.contains("target.tunEstablished = false;")
                        && forceStopBlock.contains("target.dispatchTeardown(() -> {")
                        && forceStopBlock.contains("target.closeTunFast();"),
                "forceStopAll must keep synchronized signature and offload slow teardown to dispatchTeardown when running");
    }

    private static void testBacknavAndBypassBgPatchMarkers() throws Exception {
        String backnavSrc = readText("scripts/backnav_patches.py");
        String[] backnavMarkers = {
                "colgram-cg59-safe-detach-attach",
                "colgram-cg59-remove-direct-full-detach",
                "colgram-cg59-onbackpressed-anim-guard",
                "colgram-cg59-close-slide-guard",
                "colgram-cg59-layoutcontainer-addview-guard",
                "colgram-cg59-slide-end-safe-detach",
                "colgram-cg59-slide-cancel-safe-detach",
                "colgram-cg59-prepare-moving-safe-attach",
                "colgram-cg59-present-remove-old-detach",
                "colgram-cg59-present-safe-attach",
                "colgram-cg59-present-safe-actionbar",
                "colgram-cg59-attachview-safe",
                "colgram-cg59-attachviewto-safe",
                "colgram-cg59-close-remove-old-detach",
                "colgram-cg59-close-safe-attach",
                "colgram-cg59-bringtofront-safe",
                "colgram-cg59-launch-predictive-back-cancel",
                "colgram-cg59-basefragment-attach-sheets"
        };
        for (String marker : backnavMarkers) {
            check(backnavSrc.contains(marker), "scripts/backnav_patches.py missing CG59 marker: " + marker);
        }
        check(backnavSrc.contains("colgramDetachViewSafe(")
                        && backnavSrc.contains("colgramEnsureAttachedToContainer(")
                        && backnavSrc.contains("colgramAttachActionBarSafe(")
                        && backnavSrc.contains("actionBarLayout.onBackCancelled()"),
                "scripts/backnav_patches.py must define safe detach/attach helpers and predictive-back cancel");

        String bypassBgSrc = readText("scripts/bypass_bg_patches.py");
        check(bypassBgSrc.contains("colgram-cg59-keepalive-no-0ms-constraint-warn")
                        && bypassBgSrc.contains("JobIntentService.java")
                        && bypassBgSrc.contains("mJobInfo = b.setOverrideDeadline(0).build();"),
                "scripts/bypass_bg_patches.py must include CG59 JobIntentService 0ms-constraint warning fix");
    }

    private static String readText(String relPath) throws IOException {
        return Files.readString(Paths.get(relPath), StandardCharsets.UTF_8);
    }

    private static String sliceBetween(String src, String startMarker, String endMarker) {
        int s = src.indexOf(startMarker);
        check(s >= 0, "start marker not found: " + startMarker);
        int e = src.indexOf(endMarker, s + startMarker.length());
        check(e > s, "end marker not found after '" + startMarker + "': " + endMarker);
        return src.substring(s, e);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}

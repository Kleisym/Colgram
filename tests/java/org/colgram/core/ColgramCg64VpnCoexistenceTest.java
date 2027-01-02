package org.colgram.core;

import android.net.VpnService;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Pure-JVM regression suite for CG64.2 VPN coexistence:
 * guarantees Colgram never steals, revokes, or fights third-party Android VPNs.
 */
public final class ColgramCg64VpnCoexistenceTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg64VpnCoexistenceTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkNoField(Class<?> cls, String name) {
        try {
            cls.getDeclaredField(name);
            throw new AssertionError("ColgramCg64VpnCoexistenceTest FAIL: forbidden field " + cls.getSimpleName() + "." + name);
        } catch (NoSuchFieldException expected) {
            checks++;
        }
    }

    private static void checkHasField(Class<?> cls, String name) {
        try {
            cls.getDeclaredField(name);
            checks++;
        } catch (NoSuchFieldException e) {
            throw new AssertionError("ColgramCg64VpnCoexistenceTest FAIL: missing field " + cls.getSimpleName() + "." + name);
        }
    }

    private static String readText(String rel) throws Exception {
        Path p = Paths.get(rel);
        if (!Files.isRegularFile(p)) {
            throw new AssertionError("Missing source file for contract check: " + p.toAbsolutePath());
        }
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static String sliceMethodBody(String source, String signaturePrefix) {
        int idx = source.indexOf(signaturePrefix);
        check(idx >= 0, "Method not found: " + signaturePrefix);
        int brace = source.indexOf('{', idx);
        check(brace >= 0, "Opening brace not found: " + signaturePrefix);
        int depth = 0;
        for (int i = brace; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(idx, i + 1);
                }
            }
        }
        throw new AssertionError("Unclosed method: " + signaturePrefix);
    }

    public static void main(String[] args) throws Exception {
        boolean savedWarpEnabled = ColgramConfig.isWarpEnabled();
        try {
            testRevokeAndExternalVpnReasonClassifier();
            testAutoRecoverPolicyGate();
            testMasqueExternalVpnAndRevokeAbortGate();
            testMasqueAlwaysOnAndStickyAndManifestContracts();
            testExplicitUserStartAndMarkerLockContracts();
            testFailoverAndYieldDisarmAutoRecover();
            testCrossProcessMarkerFallbacks();
            System.out.println("ColgramCg64VpnCoexistenceTest: ALL " + checks + " CHECKS PASSED");
        } finally {
            ColgramConfig.setWarpEnabled(savedWarpEnabled);
            ColgramWarpTunnel.resetFailoverStateForTest();
        }
    }

    private static void testRevokeAndExternalVpnReasonClassifier() {
        check(ColgramWarpTunnel.isRevokeOrExternalVpnReason("Разрешение Android VPN отозвано"),
                "RU revoked reason must match");
        check(ColgramWarpTunnel.isRevokeOrExternalVpnReason("Нужно разрешение Android на VPN"),
                "RU permission needed reason must match");
        check(ColgramWarpTunnel.isRevokeOrExternalVpnReason("VPN permission revoked"),
                "EN revoked reason must match");
        check(ColgramWarpTunnel.isRevokeOrExternalVpnReason("VPN permission revoked by system"),
                "EN revoked long reason must match");
        check(ColgramWarpTunnel.isRevokeOrExternalVpnReason("VPN consent"),
                "EN VPN consent reason must match");
        check(ColgramWarpTunnel.isRevokeOrExternalVpnReason("Активен другой Android VPN"),
                "RU active external VPN reason must match");
        check(ColgramWarpTunnel.isRevokeOrExternalVpnReason("внешний VPN"),
                "RU external VPN reason must match");
        check(ColgramWarpTunnel.isRevokeOrExternalVpnReason("External VPN active"),
                "EN external VPN reason must match");
        check(ColgramWarpTunnel.isRevokeOrExternalVpnReason("Android не создал интерфейс VPN"),
                "RU establish-null reason must match");

        check(ColgramWarpTunnel.isRevokeReasonOnly("Разрешение Android VPN отозвано")
                        && !ColgramWarpTunnel.isExternalVpnReasonOnly("Разрешение Android VPN отозвано"),
                "Revoke reason must classify as revoke-only");
        check(ColgramWarpTunnel.isExternalVpnReasonOnly("Активен другой Android VPN")
                        && !ColgramWarpTunnel.isRevokeReasonOnly("Активен другой Android VPN"),
                "External VPN reason must classify as external-only");

        check(!ColgramWarpTunnel.isRevokeOrExternalVpnReason("storage permission denied"),
                "Generic storage permission denied must NOT match VPN revoke");
        check(!ColgramWarpTunnel.isRevokeOrExternalVpnReason("нет разрешения на уведомления"),
                "Generic notification permission text must NOT match VPN revoke");
        check(!ColgramWarpTunnel.isRevokeOrExternalVpnReason(null),
                "null reason must not match");
        check(!ColgramWarpTunnel.isRevokeOrExternalVpnReason(""),
                "empty reason must not match");
        check(!ColgramWarpTunnel.isRevokeOrExternalVpnReason("Соединение WARP потеряно (таймаут канала)"),
                "Transient timeout must remain eligible for recovery");
        check(!ColgramWarpTunnel.isRevokeOrExternalVpnReason("Сервис WARP остановлен системой"),
                "System stop without revoke must remain eligible");
    }

    private static void testAutoRecoverPolicyGate() {
        check(ColgramWarpTunnel.shouldAllowAutoRecover(true, "таймаут канала", false, false),
                "Transient failure without revoke/external VPN may auto-recover");
        check(!ColgramWarpTunnel.shouldAllowAutoRecover(false, "таймаут канала", false, false),
                "Explicitly disabled auto-recover must stay false");
        check(!ColgramWarpTunnel.shouldAllowAutoRecover(false, null, false, false),
                "Explicitly disabled auto-recover with null reason must stay false");
        check(!ColgramWarpTunnel.shouldAllowAutoRecover(true, "Разрешение Android VPN отозвано", false, false),
                "Revoked reason must force auto-recover off");
        check(!ColgramWarpTunnel.shouldAllowAutoRecover(true, "Активен другой Android VPN", false, false),
                "External VPN reason must force auto-recover off");
        check(!ColgramWarpTunnel.shouldAllowAutoRecover(true, "таймаут канала", true, false),
                "Live external VPN flag must force auto-recover off");
        check(!ColgramWarpTunnel.shouldAllowAutoRecover(true, "таймаут канала", false, true),
                "Live revoked permission flag must force auto-recover off");
    }

    private static void testMasqueExternalVpnAndRevokeAbortGate() {
        boolean[] flags = {false, true};
        for (boolean prepared : flags) {
            for (boolean externalVpn : flags) {
                for (boolean api30Plus : flags) {
                    for (boolean reconnecting : flags) {
                        boolean expected = !prepared || (externalVpn && (api30Plus || !reconnecting));
                        boolean actual = ColgramMasqueVpnService.shouldAbortForExternalVpnOrRevoke(
                                prepared, externalVpn, api30Plus, reconnecting);
                        check(actual == expected,
                                "shouldAbortForExternalVpnOrRevoke(" + prepared + "," + externalVpn
                                        + "," + api30Plus + "," + reconnecting + ") expected " + expected);
                    }
                }
            }
        }
    }

    private static void testMasqueAlwaysOnAndStickyAndManifestContracts() throws Exception {
        Field actionStartField = ColgramMasqueVpnService.class.getDeclaredField("ACTION_START");
        actionStartField.setAccessible(true);
        String actionStart = (String) actionStartField.get(null);
        String[] actions = {VpnService.SERVICE_INTERFACE, actionStart, null};
        boolean[] flags = {false, true};
        for (String action : actions) {
            for (boolean nullIntent : flags) {
                for (boolean unlocked : flags) {
                    for (boolean warpWasActive : flags) {
                        boolean expected = unlocked && warpWasActive
                                && (VpnService.SERVICE_INTERFACE.equals(action) || nullIntent);
                        boolean actual = ColgramMasqueVpnService.shouldRestoreFromAlwaysOn(
                                action, nullIntent, unlocked, warpWasActive);
                        check(actual == expected,
                                "shouldRestoreFromAlwaysOn(" + action + "," + nullIntent
                                        + "," + unlocked + "," + warpWasActive + ") expected " + expected);
                    }
                }
            }
        }

        String svcSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java");
        String onStart = sliceMethodBody(svcSrc, "public int onStartCommand(");
        check(!onStart.contains("START_STICKY") || !onStart.matches("(?s).*\\bSTART_STICKY\\b.*"),
                "ColgramMasqueVpnService.onStartCommand must never return START_STICKY");
        check(!svcSrc.contains("return START_STICKY;"),
                "ColgramMasqueVpnService must never return START_STICKY anywhere");
        check(onStart.contains("if (!hadPriorCleanup && running && isTunAlive() && isNativeSessionHealthy()")
                        && onStart.contains("return START_NOT_STICKY;"),
                "Re-entrant ACTION_START branch must return START_NOT_STICKY");
        check(onStart.contains("launchBootstrapWorker(")
                        && onStart.endsWith("return START_NOT_STICKY;\n    }"),
                "Initial ACTION_START path must return START_NOT_STICKY");

        String stopRevoked = sliceMethodBody(svcSrc, "private void stopRevoked(");
        String stopExternal = sliceMethodBody(svcSrc, "private void stopForExternalVpn(");
        check(stopRevoked.contains("ColgramWarpMasqueTunnel.setRevokedMarkerForGeneration(this, serviceSessionGen);"),
                "stopRevoked must persist generation-guarded revoked marker");
        check(!stopExternal.contains("setRevokedMarker"),
                "stopForExternalVpn must NOT write revoked marker on transient external VPN");

        String coreManifest = readText("colgram-core/src/main/AndroidManifest.xml");
        check(coreManifest.contains("android:name=\"android.net.VpnService.SUPPORTS_ALWAYS_ON\"")
                        && coreManifest.contains("android:value=\"false\""),
                "colgram-core manifest must set SUPPORTS_ALWAYS_ON=false");
        String wgManifest = readText("vendor/colgram-wireguard/src/main/AndroidManifest.xml");
        check(wgManifest.contains("android:name=\"android.net.VpnService.SUPPORTS_ALWAYS_ON\"")
                        && wgManifest.contains("android:value=\"false\""),
                "vendor/colgram-wireguard manifest must set SUPPORTS_ALWAYS_ON=false");
    }

    private static void testExplicitUserStartAndMarkerLockContracts() throws Exception {
        checkNoField(ColgramWarpTunnel.class, "explicitUiStartRequested");
        checkHasField(ColgramConfig.class, "WARP_DESIRED_MARKER_LOCK");
        checkHasField(ColgramWarpMasqueTunnel.class, "REVOKED_MARKER_LOCK");

        Field extraField = ColgramMasqueVpnService.class.getDeclaredField("EXTRA_EXPLICIT_USER_START");
        extraField.setAccessible(true);
        check("explicit_user_start".equals(extraField.get(null)),
                "EXTRA_EXPLICIT_USER_START must equal explicit_user_start");

        // Verify 3-arg bringUp overload exists and rejects stale epoch cleanly without mutating state.
        long staleEpoch = ColgramRouteEpoch.snapshot() - 1L;
        boolean threwInterrupted = false;
        try {
            ColgramWarpTunnel.bringUp(null, staleEpoch, false);
        } catch (InterruptedException expected) {
            threwInterrupted = true;
        }
        check(threwInterrupted, "bringUp(null, staleEpoch, false) must fail fast with InterruptedException");

        // Verify service-side explicit start & persistAlwaysOnState(true, ...) !userStopped guards.
        String svcSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java");
        String onStart = sliceMethodBody(svcSrc, "public int onStartCommand(");
        check(onStart.contains("intent.getBooleanExtra(EXTRA_EXPLICIT_USER_START, false)")
                        && onStart.contains("lastStartExplicit = explicitUserStart;"),
                "onStartCommand must derive lastStartExplicit solely from EXTRA_EXPLICIT_USER_START");
        check(!onStart.contains("lastStartExplicit = !alwaysOnRestore;"),
                "onStartCommand must NOT mark non-UI ACTION_START as explicit");

        int persistTrueCount = 0;
        int searchFrom = 0;
        String needle = "persistAlwaysOnState(true,";
        while (true) {
            int pos = svcSrc.indexOf(needle, searchFrom);
            if (pos < 0) break;
            persistTrueCount++;
            String window = svcSrc.substring(Math.max(0, pos - 120), pos);
            check(window.contains("if (!userStopped && current(attempt))"),
                    "persistAlwaysOnState(true, ...) must be guarded by if (!userStopped && current(attempt))");
            searchFrom = pos + needle.length();
        }
        check(persistTrueCount >= 2,
                "Expected at least 2 persistAlwaysOnState(true, ...) sites (v1 and v2), found " + persistTrueCount);

        // Verify ColgramConfig reloadFromDisk() re-syncs desired marker and resetForTest() clears markerDirRef.
        String cfgSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramConfig.java");
        String reloadBody = sliceMethodBody(cfgSrc, "public static void reloadFromDisk()");
        check(reloadBody.contains("syncWarpDesiredMarker(appContextRef);"),
                "reloadFromDisk() must re-sync colgram_warp_desired marker");
        String resetBody = sliceMethodBody(cfgSrc, "static void resetForTest()");
        check(resetBody.contains("markerDirRef = null;"),
                "resetForTest() must reset markerDirRef = null");

        // Verify UI / call-route callers pass explicitUserStart=true.
        String settingsSrc = readText("scripts/templates/ColgramSettingsActivity.java");
        check(settingsSrc.contains("ColgramWarpTunnel.bringUp(context.getApplicationContext(), routeEpoch, true);"),
                "ColgramSettingsActivity must pass explicitUserStart=true");
        String proxyIncSrc = readText("scripts/templates/ProxyListWarpControls.java.inc");
        check(proxyIncSrc.contains("ColgramWarpTunnel.bringUp(context, routeEpoch, true);"),
                "ProxyListWarpControls must pass explicitUserStart=true");
        String callRoutesSrc = readText("scripts/templates/ColgramCallRoutes.java");
        check(callRoutesSrc.contains("ColgramWarpTunnel.bringUp(work.app, work.epoch, true);"),
                "ColgramCallRoutes must pass explicitUserStart=true");
        String cg36Src = readText("scripts/cg36_warp_ui_patches.py");
        check(cg36Src.contains("COLGRAM_CG36_WARP_EXPLICIT_START = 1")
                        && cg36Src.contains("ColgramWarpTunnel.bringUp(context, routeEpoch, true);"),
                "cg36_warp_ui_patches.py must pass explicitUserStart=true");
    }

    private static void testFailoverAndYieldDisarmAutoRecover() throws Exception {
        ColgramWarpTunnel.resetFailoverStateForTest();
        ColgramConfig.setWarpEnabled(null, false);
        ColgramWarpTunnel.clearFailure();
        ColgramWarpTunnel.yieldToExternalVpn(null, "Активен другой Android VPN");
        check(!ColgramWarpTunnel.isAutoRecoverWanted(),
                "yieldToExternalVpn with hadState==false must leave autoRecoverWanted false");
        check(!ColgramWarpTunnel.isFailoverBypassActive(),
                "yieldToExternalVpn with hadState==false must return early without failover banner");

        ColgramWarpTunnel.resetFailoverStateForTest();
        ColgramWarpTunnel.engageBypassFailover(null, "Разрешение Android VPN отозвано", true);
        check(!ColgramWarpTunnel.isAutoRecoverWanted(),
                "engageBypassFailover on revoke must NOT arm autoRecoverWanted");

        ColgramWarpTunnel.resetFailoverStateForTest();
        ColgramWarpTunnel.engageBypassFailover(null, "Активен другой Android VPN", true);
        check(!ColgramWarpTunnel.isAutoRecoverWanted(),
                "engageBypassFailover on external VPN must NOT arm autoRecoverWanted");

        ColgramWarpTunnel.resetFailoverStateForTest();
        ColgramWarpTunnel.engageBypassFailover(null, null, false);
        check(!ColgramWarpTunnel.isAutoRecoverWanted(),
                "engageBypassFailover with enableAutoRecover=false and null reason must NOT arm autoRecoverWanted");

        ColgramWarpTunnel.resetFailoverStateForTest();
        ColgramWarpTunnel.engageBypassFailover(null, "таймаут канала", true);
        check(ColgramWarpTunnel.isAutoRecoverWanted(),
                "engageBypassFailover on transient timeout arms autoRecoverWanted");
        ColgramWarpTunnel.clearFailure();
        check(!ColgramWarpTunnel.isAutoRecoverWanted(),
                "clearFailure must disarm autoRecoverWanted");
        ColgramWarpTunnel.engageBypassFailover(null, "таймаут канала", true);
        check(ColgramWarpTunnel.isAutoRecoverWanted(),
                "engageBypassFailover re-arms autoRecoverWanted on transient timeout");
        ColgramWarpTunnel.yieldToExternalVpn(null, "Активен другой Android VPN");
        check(!ColgramWarpTunnel.isAutoRecoverWanted(),
                "yieldToExternalVpn must disarm autoRecoverWanted");
        check(!ColgramWarpTunnel.isUp(),
                "yieldToExternalVpn must leave WARP down");
    }

    private static void testCrossProcessMarkerFallbacks() {
        ColgramConfig.setWarpEnabled(null, false);
        check(!ColgramConfig.isWarpDesiredCrossProcess(null),
                "isWarpDesiredCrossProcess(null) must fall back to false when warpEnabled=false");
        ColgramConfig.setWarpEnabled(null, true);
        check(ColgramConfig.isWarpDesiredCrossProcess(null),
                "isWarpDesiredCrossProcess(null) must fall back to true when warpEnabled=true");
        check(!ColgramWarpMasqueTunnel.hasRevokedMarker(null),
                "hasRevokedMarker(null) must safely return false");
    }
}

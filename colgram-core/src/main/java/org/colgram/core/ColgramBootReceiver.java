package org.colgram.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * ColgramBootReceiver — brings the background sync back after a reboot or an app update.
 *
 * Strictly handles protected system boot/unlock/update actions only. Internal app alarms and
 * notification actions are routed to non-exported {@link ColgramInternalReceiver}.
 *
 *   BOOT_COMPLETED      - the phone finished booting. Needs RECEIVE_BOOT_COMPLETED in the manifest.
 *   QUICKBOOT_POWERON   - OEM fast-boot completion broadcast.
 *   USER_UNLOCKED       - CE storage unlocked after reboot (belt-and-suspenders if boot was deferred).
 *   MY_PACKAGE_REPLACED - the app was updated in place.
 */
public class ColgramBootReceiver extends BroadcastReceiver {

    private static final String TAG = "ColgramBootReceiver";
    /** Kept here for compatibility with callers and tests; handled by ColgramInternalReceiver. */
    public static final String ACTION_BROADCAST_TICK = "org.colgram.messenger.ACTION_BROADCAST_TICK";
    public static final String ACTION_USER_UNLOCKED = "android.intent.action.USER_UNLOCKED";

    static boolean isAllowedBootAction(String action) {
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || ACTION_USER_UNLOCKED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "com.htc.intent.action.QUICKBOOT_POWERON".equals(action);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        if (!isAllowedBootAction(action)) {
            return;
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (!ColgramBootJobService.isUserUnlocked(app)) {
            Log.i(TAG, "deferring " + action + " until CE storage unlocks (USER_UNLOCKED)");
            return;
        }
        Log.i(TAG, "received " + action + " - bootstrapping background services and boot bridge job");
        try {
            ColgramConfig.init(app);
        } catch (Throwable t) {
            Log.w(TAG, "ColgramConfig init failed on boot: " + t);
        }

        boolean keepAliveNeeded = false;
        try {
            keepAliveNeeded = ColgramConfig.isAlwaysBackgroundEnabled()
                    || ColgramForegroundService.hasConfiguredBotTokens(app)
                    || ColgramColemailerEngine.isBackgroundBroadcastActive();
        } catch (Throwable t) {
            Log.w(TAG, "boot keepalive policy check failed: " + t);
        }

        if (keepAliveNeeded) {
            try {
                ColgramForegroundService.startFromBootReceiver(app, action);
            } catch (Throwable t) {
                Log.w(TAG, "direct boot FGS start failed; falling back to boot bridge job: " + t);
            }
            try {
                if (ColgramConfig.isWarpEnabled()
                        && !ColgramWarpMasqueTunnel.hasRevokedMarker(app)
                        && !ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(app)
                        && android.net.VpnService.prepare(app) == null) {
                    ColgramMasqueVpnService.start(
                            app,
                            ColgramWarpMasqueTunnel.localAddress(app),
                            ColgramWarpMasqueTunnel.effectiveEdgeForDial(app));
                }
            } catch (Throwable t) {
                // Never flip warp_enabled=false on a background boot restriction.
                Log.w(TAG, "boot WARP restore deferred: " + t);
            }
        }

        // Belt-and-suspenders: keep ColgramBootJobService scheduled so recovery runs even if
        // OEM restrictions or a transient error blocked the direct boot FGS start.
        try {
            ColgramBootJobService.schedule(app);
        } catch (Throwable t) {
            Log.w(TAG, "boot bridge scheduling failed: " + t);
        }
    }

    /** True when this build declares the receiver, used by the patcher's preflight check. */
    public static boolean isSupportedOn() {
        return Build.VERSION.SDK_INT >= 1;
    }
}

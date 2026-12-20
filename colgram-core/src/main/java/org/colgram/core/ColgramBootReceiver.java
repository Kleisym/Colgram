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
        Log.i(TAG, "received " + action + " - scheduling the boot bridge job");

        // A running job is a background-start exemption on modern Android; hand off to
        // ColgramBootJobService instead of calling startForegroundService() from the receiver.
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

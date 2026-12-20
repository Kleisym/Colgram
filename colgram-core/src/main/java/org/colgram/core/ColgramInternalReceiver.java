package org.colgram.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Internal-only (android:exported="false") receiver for app-initiated alarms and notification
 * actions. Keeping these off exported {@link ColgramBootReceiver} prevents third-party apps
 * from triggering Doze keepalive pulses, broadcast ticks, or bypass enablement via explicit
 * intents.
 */
public class ColgramInternalReceiver extends BroadcastReceiver {

    private static final String TAG = "ColgramInternalRx";
    public static final String ACTION_BROADCAST_TICK = ColgramBootReceiver.ACTION_BROADCAST_TICK;

    static boolean isInternalAction(String action) {
        return ColgramForegroundService.ACTION_DOZE_KEEPALIVE.equals(action)
                || ACTION_BROADCAST_TICK.equals(action)
                || ColgramBypassNotice.ACTION_ENABLE_BYPASS.equals(action);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        if (!isInternalAction(action)) {
            return;
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (!ColgramBootJobService.isUserUnlocked(app)) {
            Log.i(TAG, "skipping " + action + " before CE user unlock");
            return;
        }
        if (ColgramForegroundService.ACTION_DOZE_KEEPALIVE.equals(action)) {
            BroadcastReceiver.PendingResult pending = null;
            try {
                pending = goAsync();
            } catch (Throwable ignored) {}
            ColgramForegroundService.handleDozeKeepalivePulse(app, pending);
            return;
        }
        if (ACTION_BROADCAST_TICK.equals(action)) {
            BroadcastReceiver.PendingResult pending = null;
            try {
                pending = goAsync();
            } catch (Throwable ignored) {}
            dispatchBroadcastTick(app, pending);
            return;
        }
        if (ColgramBypassNotice.ACTION_ENABLE_BYPASS.equals(action)) {
            Log.i(TAG, "bypass requested from internal notice");
            ColgramProxyManager.enableBypassFromNotification(app);
        }
    }

    static void dispatchBroadcastTick(Context app, BroadcastReceiver.PendingResult pending) {
        boolean handedOff = false;
        try {
            Class<?> bridge = Class.forName("org.telegram.messenger.ColgramNativeColemailerBridge");
            java.lang.reflect.Method m = bridge.getMethod(
                    "onDozeBroadcastAlarm", Context.class, BroadcastReceiver.PendingResult.class);
            m.invoke(null, app, pending);
            handedOff = true;
        } catch (Throwable t) {
            Log.w(TAG, "broadcast tick dispatch failed: " + t.getMessage());
        } finally {
            if (!handedOff && pending != null) {
                try {
                    pending.finish();
                } catch (Throwable ignored) {}
            }
        }
    }
}

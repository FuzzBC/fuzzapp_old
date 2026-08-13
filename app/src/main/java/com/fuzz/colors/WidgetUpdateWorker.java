package com.fuzz.colors;

/*
 * ============================================================
 *  WidgetUpdateWorker.java
 * ============================================================
 *  WorkManager Worker driving both widgets' background refresh - runs
 *  WidgetStatusFetcher.fetch() (headless local-UDP-then-MQTT-cloud, same
 *  fallback order as the live app), caches whatever it got into
 *  SharedPreferences, then pushes the result onto every placed instance
 *  of BOTH FuzzWidgetProvider (4x1 strip) and FuzzWidgetStackProvider
 *  (1x3 stack) - one fetch, two widget shapes. Scheduled periodically via
 *  WidgetScheduling.ensurePeriodicRefresh() (called from either
 *  provider's onEnabled()) and enqueued once on demand from
 *  FuzzWidgetProvider's ACTION_REFRESH handler.
 * ============================================================
 */

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

public class WidgetUpdateWorker extends Worker {

    private static final String TAG = "WIDGET_WORKER";

    /** Silent, minimum-importance channel - only ever posted when a real cold connection is about to be attempted (see doWork()), not on every refresh. */
    private static final String NOTIF_CHANNEL_ID = "widget_refresh";
    private static final int    NOTIF_ID         = 4201;

    public WidgetUpdateWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    /**
     * Promotes this Worker to run as a real foreground service for the
     * duration of doWork() - real protection against the OS killing the
     * background process mid-connect, which a WifiLock/network constraint
     * alone can't provide (those only affect the radio, not process
     * lifetime). Best-effort: if promotion fails for any reason, doWork()
     * still proceeds as a plain background attempt rather than aborting.
     */
    private void _promoteToForeground() {
        try {
            Context ctx = getApplicationContext();
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                NotificationChannel channel = new NotificationChannel(
                        NOTIF_CHANNEL_ID, "Widget refresh", NotificationManager.IMPORTANCE_MIN);
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }
            android.app.Notification notification = new NotificationCompat.Builder(ctx, NOTIF_CHANNEL_ID)
                    .setSmallIcon(R.mipmap._fuzz_icon_foreground)
                    .setContentTitle("FuZz widget")
                    .setContentText("Refreshing…")
                    .setPriority(NotificationCompat.PRIORITY_MIN)
                    .setOngoing(true)
                    .build();

            ForegroundInfo info = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ? new ForegroundInfo(NOTIF_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    : new ForegroundInfo(NOTIF_ID, notification);
            setForegroundAsync(info).get();
            Log.d(TAG, "promoted to foreground service for this fetch");
        } catch (Throwable t) {
            Log.w(TAG, "foreground promotion failed, continuing as background work: " + t.getMessage());
        }
    }

    @NonNull
    @Override
    public Result doWork() {
        Log.d(TAG, "doWork() starting");
        Context ctx = getApplicationContext();
        // Only promote when the app ISN'T already holding a live MQTT
        // session - when it is, WidgetStatusFetcher takes a fast cache-read
        // shortcut with no network call at all (see isLiveSessionUp() there),
        // so there's nothing for a foreground service to protect and no
        // notification should appear. When it's false, UDP almost always
        // times out in practice (board rarely reachable on the LAN when the
        // widget fires) and a real cold MQTT connect follows - exactly the
        // case that needs protection from the OS killing this process
        // mid-connect.
        if (!MqttTransport.isLiveSessionUp()) {
            _promoteToForeground();
        }
        WidgetStatusFetcher.Result result = WidgetStatusFetcher.fetch(ctx);

        if (result != null) {
            Log.d(TAG, "caching result: transport=[" + result.transport + "] temp=[" + result.tempC
                    + "] hum=[" + result.humPct + "] diffuserPct=[" + result.diffuserPct + "] noWater=[" + result.noWater + "]");
            SharedPreferences.Editor editor = ctx.getSharedPreferences(
                    WidgetScheduling.PREFS_NAME, Context.MODE_PRIVATE).edit();
            if (result.tempC != null)       editor.putInt(WidgetScheduling.KEY_TEMP, result.tempC);
            if (result.humPct != null)      editor.putInt(WidgetScheduling.KEY_HUM, result.humPct);
            if (result.diffuserPct != null) editor.putInt(WidgetScheduling.KEY_DIFFUSER_PCT, result.diffuserPct);
            if (result.noWater != null)     editor.putBoolean(WidgetScheduling.KEY_NO_WATER, result.noWater);
            editor.putString(WidgetScheduling.KEY_TRANSPORT, result.transport);
            editor.putLong(WidgetScheduling.KEY_LAST_UPDATE, System.currentTimeMillis());
            editor.putBoolean(WidgetScheduling.KEY_LAST_FETCH_FAILED, false);
            editor.apply();
        } else {
            String detail = WidgetStatusFetcher.lastFailReason != null
                    ? WidgetStatusFetcher.lastFailReason : "unknown failure";
            Log.d(TAG, "fetch() returned null - board unreachable (" + detail + ") - keeping last cached values but flagging the error");
            // Cached temp/hum/diffuser values are deliberately left untouched
            // (still the last real reading), but this flag tells both
            // providers to show "Error" instead of a timestamp that would
            // otherwise look like a fresh, successful update, and lets Main
            // print the detailed reason to the Term console next time the
            // app is opened (see Main.onCreate()).
            ctx.getSharedPreferences(WidgetScheduling.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(WidgetScheduling.KEY_LAST_FETCH_FAILED, true)
                    .putString(WidgetScheduling.KEY_LAST_FETCH_ERROR_DETAIL, detail)
                    // A FRESH failure - un-ack it even if a previous, different
                    // failure had already been shown/acked, so Main.onCreate()
                    // surfaces this new one instead of treating it as already-seen.
                    .putBoolean(WidgetScheduling.KEY_LAST_FETCH_ERROR_ACKED, false)
                    .apply();
        }
        // Whether or not this attempt actually reached the board: refresh
        // every placed widget (both shapes) so the strip's "Refreshing…"
        // state clears either way. A board that's simply offline isn't a
        // worker failure (that would trigger WorkManager's own retry/
        // backoff for no reason) - it's just next cycle's problem, same as
        // the app's own transport supervisor treats a dropped link.
        FuzzWidgetProvider.updateAllWidgets(ctx);
        FuzzWidgetStackProvider.updateAllWidgets(ctx);

        Log.d(TAG, "doWork() done");
        return Result.success();
    }
}

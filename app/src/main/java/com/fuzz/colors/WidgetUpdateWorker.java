package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        WidgetUpdateWorker.java
 * Description: WorkManager Worker driving both widgets' background
 *              refresh - runs WidgetStatusFetcher.fetch() (headless
 *              local-UDP-then-MQTT-cloud, same fallback order as the live
 *              app), caches whatever it got into SharedPreferences, then
 *              pushes the result onto every placed instance of BOTH
 *              FuzzWidgetProvider (4x1 strip) and FuzzWidgetStackProvider
 *              (1x3 stack) - one fetch, two widget shapes. Scheduled
 *              periodically via WidgetScheduling.ensurePeriodicRefresh()
 *              (called from either provider's onEnabled()) and enqueued
 *              once on demand from FuzzWidgetProvider's ACTION_REFRESH
 *              handler.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.app.NotificationChannel;                               // notification channel for the foreground-service promotion
import android.app.NotificationManager;                               // creates the notification channel
import android.content.Context;                                       // Android context for services/prefs
import android.content.SharedPreferences;                             // caches the fetched result for the widgets to read
import android.os.Build;                                              // SDK version checks for channel/foreground-type APIs
import android.util.Log;                                              // diagnostic logging throughout the work cycle

import androidx.annotation.NonNull;                                   // marks non-null constructor/method parameters
import androidx.core.app.NotificationCompat;                          // builds the foreground-service notification
import androidx.work.ForegroundInfo;                                  // foreground-service promotion info
import androidx.work.Worker;                                          // base class this WorkManager worker extends
import androidx.work.WorkerParameters;                                // constructor parameters passed by WorkManager

public class WidgetUpdateWorker extends Worker {                     // background WorkManager job refreshing both widget shapes

    private static final String TAG = "WIDGET_WORKER";               // log tag for this class

    /** Silent, minimum-importance channel - only ever posted when a real cold connection is about to be attempted (see doWork()), not on every refresh. */
    private static final String NOTIF_CHANNEL_ID = "widget_refresh"; // notification channel id for the foreground promotion
    private static final int    NOTIF_ID         = 4201;             // fixed notification id for the foreground promotion

    /**
     * Creates the worker. Required constructor signature for WorkManager.
     *
     * @param context Application context, supplied by WorkManager.
     * @param params  Worker parameters, supplied by WorkManager.
     */
    public WidgetUpdateWorker(@NonNull Context context, @NonNull WorkerParameters params) { // WorkManager-required constructor
        super(context, params);                                        // delegate to the base Worker constructor
    }

    /**
     * Promotes this Worker to run as a real foreground service for the
     * duration of doWork() - real protection against the OS killing the
     * background process mid-connect, which a WifiLock/network constraint
     * alone can't provide (those only affect the radio, not process
     * lifetime). Best-effort: if promotion fails for any reason, doWork()
     * still proceeds as a plain background attempt rather than aborting.
     *
     * @returns "OK" if the promotion genuinely took effect, or
     *          "FAILED: <ExceptionClass>: <message>" if it didn't - never
     *          throws, doWork() proceeds as plain background work either
     *          way, but now the caller can actually tell which happened
     *          instead of it being silently swallowed (see TAG=WIDGET_WORKER
     *          Logcat history: this used to discard the real outcome, which
     *          is exactly the ambiguity that made a real MQTT connect
     *          failure indistinguishable from Doze/background-start killing
     *          this promotion itself - one repeatable failure investigated
     *          this session couldn't be pinned down further without this).
     */
    private String _promoteToForeground() {                          // promotes worker to a foreground service, reporting the real outcome
        try {
            Context ctx = getApplicationContext();                     // resolve the application context
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE); // notification service
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) { // channels required on API 26+
                NotificationChannel channel = new NotificationChannel(
                        NOTIF_CHANNEL_ID, "Widget refresh", NotificationManager.IMPORTANCE_MIN); // minimum-importance silent channel
                channel.setShowBadge(false);                             // no launcher badge for this channel
                nm.createNotificationChannel(channel);                   // register the channel (idempotent)
            }
            android.app.Notification notification = new NotificationCompat.Builder(ctx, NOTIF_CHANNEL_ID)
                    .setSmallIcon(R.mipmap._fuzz_icon_foreground)        // app icon for the notification
                    .setContentTitle("FuZz widget")                      // notification title
                    .setContentText("Refreshing…")                      // notification body text
                    .setPriority(NotificationCompat.PRIORITY_MIN)        // lowest priority, minimally intrusive
                    .setOngoing(true)                                     // not user-dismissible while active
                    .build();                                             // build the notification

            ForegroundInfo info = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ? new ForegroundInfo(NOTIF_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) // typed foreground info on API 29+
                    : new ForegroundInfo(NOTIF_ID, notification);         // untyped foreground info on older APIs
            setForegroundAsync(info).get();                              // block until the promotion actually takes effect
            Log.d(TAG, "promoted to foreground service for this fetch"); // log the successful promotion
            return "OK";                                                  // promotion genuinely took effect
        } catch (Throwable t) {                                          // promotion failed for any reason
            String detail = "FAILED: " + t.getClass().getSimpleName() + ": " + t.getMessage(); // real exception type + message, not just the message
            Log.w(TAG, "foreground promotion failed, continuing as background work: " + detail); // log and continue anyway
            return detail;                                                // report the real failure so the caller isn't guessing
        }
    }

    /**
     * Fetches fresh status, caches it, and refreshes both widget shapes.
     *
     * @returns {@link Result#success()} always - a board that's offline is
     *          not treated as a worker failure.
     */
    @NonNull
    @Override
    public Result doWork() {                                        // fetches status, caches it, refreshes both widget types
        Log.d(TAG, "doWork() starting");                               // log the work cycle start
        Context ctx = getApplicationContext();                          // resolve the application context
        DiagLog.log(ctx, "WIDGET_WORKER", "doWork() starting, liveSessionUp=" + MqttTransport.isLiveSessionUp()); // durable trail: every cycle, not just failures
        // Only promote when the app ISN'T already holding a live MQTT
        // session - when it is, WidgetStatusFetcher takes a fast cache-read
        // shortcut with no network call at all (see isLiveSessionUp() there),
        // so there's nothing for a foreground service to protect and no
        // notification should appear. When it's false, UDP almost always
        // times out in practice (board rarely reachable on the LAN when the
        // widget fires) and a real cold MQTT connect follows - exactly the
        // case that needs protection from the OS killing this process
        // mid-connect.
        String fgStatus = "skipped (live session already up)";          // default when promotion wasn't even attempted
        if (!MqttTransport.isLiveSessionUp()) {                         // no existing live session to piggyback on
            fgStatus = _promoteToForeground();                           // protect the likely cold-connect attempt, and remember whether it actually took
        }
        WidgetStatusFetcher.Result result = WidgetStatusFetcher.fetch(ctx); // run the headless UDP-then-MQTT fetch

        if (result != null) {                                            // fetch produced a usable result
            Log.d(TAG, "caching result: transport=[" + result.transport + "] temp=[" + result.tempC
                    + "] hum=[" + result.humPct + "] diffuserPct=[" + result.diffuserPct + "] noWater=[" + result.noWater + "]"); // log the result being cached
            SharedPreferences.Editor editor = ctx.getSharedPreferences(
                    WidgetScheduling.PREFS_NAME, Context.MODE_PRIVATE).edit(); // open the widget cache prefs for editing
            if (result.tempC != null)       editor.putInt(WidgetScheduling.KEY_TEMP, result.tempC); // cache temperature if present
            if (result.humPct != null)      editor.putInt(WidgetScheduling.KEY_HUM, result.humPct); // cache humidity if present
            if (result.diffuserPct != null) editor.putInt(WidgetScheduling.KEY_DIFFUSER_PCT, result.diffuserPct); // cache diffuser percent if present
            if (result.noWater != null)     editor.putBoolean(WidgetScheduling.KEY_NO_WATER, result.noWater); // cache out-of-water flag if present
            editor.putString(WidgetScheduling.KEY_TRANSPORT, result.transport); // cache which transport answered
            editor.putLong(WidgetScheduling.KEY_LAST_UPDATE, System.currentTimeMillis()); // stamp the successful update time
            editor.putBoolean(WidgetScheduling.KEY_LAST_FETCH_FAILED, false); // clear any prior failure flag
            editor.apply();                                              // commit the cache update asynchronously
            DiagLog.log(ctx, "WIDGET_WORKER", "doWork() SUCCESS via " + result.transport); // durable trail: successful cycle
        } else {                                                          // fetch failed on both transports
            String detail = "fgService=[" + fgStatus + "]; " + (WidgetStatusFetcher.lastFailReason != null
                    ? WidgetStatusFetcher.lastFailReason : "unknown failure"); // resolve a human-readable failure detail, prefixed with whether foreground protection actually took effect
            Log.d(TAG, "fetch() returned null - board unreachable (" + detail + ") - keeping last cached values but flagging the error"); // log the failure
            DiagLog.log(ctx, "WIDGET_WORKER", "doWork() FAILED " + detail); // durable trail: full failure cycle, always written even if nobody's watching Logcat
            // Cached temp/hum/diffuser values are deliberately left untouched
            // (still the last real reading), but this flag tells both
            // providers to show "Error" instead of a timestamp that would
            // otherwise look like a fresh, successful update, and lets Main
            // print the detailed reason to the Term console next time the
            // app is opened (see Main.onCreate()).
            ctx.getSharedPreferences(WidgetScheduling.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(WidgetScheduling.KEY_LAST_FETCH_FAILED, true) // flag the failure for both widget providers
                    .putString(WidgetScheduling.KEY_LAST_FETCH_ERROR_DETAIL, detail) // store the detailed reason for later display
                    // A FRESH failure - un-ack it even if a previous, different
                    // failure had already been shown/acked, so Main.onCreate()
                    // surfaces this new one instead of treating it as already-seen.
                    .putBoolean(WidgetScheduling.KEY_LAST_FETCH_ERROR_ACKED, false) // reset the acknowledged flag for this fresh failure
                    .apply();                                             // commit the failure state asynchronously
        }
        // Whether or not this attempt actually reached the board: refresh
        // every placed widget (both shapes) so the strip's "Refreshing…"
        // state clears either way. A board that's simply offline isn't a
        // worker failure (that would trigger WorkManager's own retry/
        // backoff for no reason) - it's just next cycle's problem, same as
        // the app's own transport supervisor treats a dropped link.
        FuzzWidgetProvider.updateAllWidgets(ctx);                        // refresh every placed 4x1 strip instance
        FuzzWidgetStackProvider.updateAllWidgets(ctx);                   // refresh every placed 1x4 stack instance

        Log.d(TAG, "doWork() done");                                    // log the work cycle end
        return Result.success();                                        // always report success, regardless of fetch outcome
    }
}

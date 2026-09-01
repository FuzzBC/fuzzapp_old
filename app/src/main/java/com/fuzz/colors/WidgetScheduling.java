package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        WidgetScheduling.java
 * Description: Shared background-refresh plumbing for every widget this
 *              app ships (currently FuzzWidgetProvider - 4x1 strip - and
 *              FuzzWidgetStackProvider - 1x3 stack). They're just two
 *              different shapes of the same data, so they share one
 *              SharedPreferences cache and exactly one periodic
 *              WorkManager job - not one job per provider, which would
 *              double the network/battery cost for no benefit and require
 *              its own coordination to avoid two fetches racing each
 *              other.
 *
 *              Centralised here rather than duplicated per-provider so
 *              onEnabled()/onDisabled() from either one can't drift out
 *              of sync with each other - in particular
 *              cancelIfNothingPlaced() has to check BOTH providers'
 *              placed instances before actually cancelling, since
 *              removing widget type A while type B is still on a home
 *              screen must not kill B's refreshes.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.appwidget.AppWidgetManager;                            // queries placed widget instances
import android.content.ComponentName;                                 // identifies each widget provider for id lookups
import android.content.Context;                                       // Android context for services/prefs
import android.content.SharedPreferences;                             // shared widget data cache
import android.util.Log;                                              // diagnostic logging throughout scheduling calls
import android.widget.RemoteViews;                                    // widget view tree, tinted by applyDiffuserState()

import androidx.core.content.ContextCompat;                           // resolves color resources
import androidx.work.Constraints;                                     // network constraint for both work requests
import androidx.work.ExistingPeriodicWorkPolicy;                      // KEEP policy for the periodic job
import androidx.work.ExistingWorkPolicy;                              // REPLACE policy for the manual one-off job
import androidx.work.NetworkType;                                     // CONNECTED network type constraint
import androidx.work.OneTimeWorkRequest;                              // manual one-off refresh request
import androidx.work.PeriodicWorkRequest;                             // recurring periodic refresh request
import androidx.work.WorkManager;                                     // enqueues/cancels both kinds of work

import java.util.concurrent.TimeUnit;                                 // time unit for the periodic interval

final class WidgetScheduling {                                        // shared periodic/manual refresh plumbing for both widgets
    private WidgetScheduling() { }                                     // static-only class, never instantiated

    private static final String TAG = "WIDGET_SCHED";                // log tag for this class

    // ---- Shared data cache (written by WidgetUpdateWorker, read by both providers) ----
    static final String PREFS_NAME       = "FuZz_Widget";            // SharedPreferences file name for the shared widget cache
    static final String KEY_TEMP         = "temp";                    // key for cached temperature
    static final String KEY_HUM          = "hum";                     // key for cached humidity
    static final String KEY_DIFFUSER_PCT = "diffuserPct";             // key for cached diffuser refill percent
    static final String KEY_NO_WATER     = "diffuserNoWater";   // true only while the board's 's' packet reports STS_Diffuser.NO_WATER
    static final String KEY_TRANSPORT    = "transport";   // "WIFI" or "CLOUD" - see WidgetStatusFetcher.Result
    static final String KEY_LAST_UPDATE  = "lastUpdateMillis";        // key for the last successful update timestamp
    /** true when the most recent fetch attempt got nothing back from either transport (WidgetStatusFetcher.fetch() returned null) - the values above are stale, not fresh. Cleared the next time a fetch actually succeeds. */
    static final String KEY_LAST_FETCH_FAILED = "lastFetchFailed";   // key for the "most recent fetch failed" flag
    /** Human-readable reason the last fetch failed (WidgetStatusFetcher.lastFailReason) - shown in the Term console when Main.onCreate() finds KEY_LAST_FETCH_FAILED set. Stale/meaningless whenever that flag is false. */
    static final String KEY_LAST_FETCH_ERROR_DETAIL = "lastFetchErrorDetail"; // key for the human-readable failure detail
    /** "Mark as read": true once Main.onCreate() has already shown THIS failure in TERM once, so opening the app again while nothing new has happened doesn't jump to TERM/reprint every single time. WidgetUpdateWorker clears it back to false every time it records a fresh failure (see its doWork()), so a NEW failure after an old one was acked still shows. */
    static final String KEY_LAST_FETCH_ERROR_ACKED = "lastFetchErrorAcked"; // key for the "already shown in TERM" flag

    /** Broadcast either provider's refresh icon sends back to itself. */
    static final String ACTION_REFRESH = "com.fuzz.colors.ACTION_WIDGET_REFRESH"; // manual-refresh broadcast action

    private static final String WORK_PERIODIC = "fuzz_widget_periodic_refresh"; // unique name for the periodic job
    private static final String WORK_MANUAL   = "fuzz_widget_manual_refresh"; // unique name for the manual one-off job
    private static final long   PERIODIC_MINUTES = 30;   // WorkManager's own floor is 15 - 30 matches the "every 15/30 min" ask at the gentler end, battery-wise

    /** Every widget provider class this app ships - checked by cancelIfNothingPlaced() before it tears down the shared job. */
    private static final Class<?>[] PROVIDERS = { FuzzWidgetProvider.class, FuzzWidgetStackProvider.class }; // every widget shape this app ships

    /** Required on both work requests below - without it, WorkManager can start doWork() the instant the OS thinks a network MIGHT be coming up (e.g. right as WiFi is still associating/getting an IP), which is exactly the kind of half-ready connectivity a cold TLS handshake to the MQTT broker doesn't survive - a very plausible source of the "MqttException - Connection lost" seen in practice even right after a fetch that should have had WiFi. CONNECTED makes WorkManager wait for an actual usable network first. */
    private static final Constraints NETWORK_CONSTRAINTS = new Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)              // require an actually-usable network, not just "coming up"
            .build();                                                    // build the shared constraint object

    /**
     * Idempotently enqueues the periodic widget-refresh job. Call from
     * onEnabled() - idempotent (KEEP policy), safe to call from either
     * provider regardless of what's already running.
     *
     * @param context Widget host context.
     * @returns void — enqueues (or leaves alone) the periodic job.
     */
    static void ensurePeriodicRefresh(Context context) {             // idempotently enqueues periodic widget-refresh job
        try {
            PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                    WidgetUpdateWorker.class, PERIODIC_MINUTES, TimeUnit.MINUTES) // recurring job at the configured interval
                    .setConstraints(NETWORK_CONSTRAINTS)                 // require a real network before running
                    .build();                                             // build the request
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    WORK_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request); // enqueue, keeping any already-scheduled job
            Log.d(TAG, "ensurePeriodicRefresh() enqueued (KEEP), every " + PERIODIC_MINUTES + " min"); // log the enqueue
        } catch (Throwable t) {                                          // WorkManager unavailable or misconfigured
            Log.e("FuzzWidget", "ensurePeriodicRefresh failed", t);      // log the failure
        }
    }

    /**
     * Re-arms the periodic job only if a widget is placed. Call from
     * MainActivity.onResume() - re-arms the periodic job, but only when
     * at least one FuZz widget is actually placed on a home screen
     * (mirrors cancelIfNothingPlaced()'s check, just inverted).
     *
     * @param context Widget host context.
     * @returns void — arms the periodic job only if warranted.
     */
    static void ensureIfAnyPlaced(Context context) {                 // re-arms periodic job only if a widget is placed
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context); // resolve the widget manager
            for (Class<?> provider : PROVIDERS) {                        // walk every widget shape this app ships
                int n = manager.getAppWidgetIds(new ComponentName(context, provider)).length; // count of placed instances
                if (n > 0) {                                              // at least one instance of this shape is placed
                    Log.d(TAG, "ensureIfAnyPlaced() - " + provider.getSimpleName() + " has " + n + " placed, arming"); // log the arm decision
                    ensurePeriodicRefresh(context);                       // arm (or re-affirm) the periodic job
                    return;                                                // one placed instance is enough, stop checking
                }
            }
            Log.v(TAG, "ensureIfAnyPlaced() - nothing placed, leaving job alone"); // nothing placed anywhere, no action taken
        } catch (Throwable t) {                                          // widget manager unavailable or misconfigured
            Log.e("FuzzWidget", "ensureIfAnyPlaced failed", t);         // log the failure
        }
    }

    /**
     * Cancels the periodic job only once every provider reports zero
     * placed instances. Call from onDisabled().
     *
     * @param context Widget host context.
     * @returns void — cancels the periodic job only if nothing remains placed.
     */
    static void cancelIfNothingPlaced(Context context) {             // cancels periodic job only if no widget instances remain
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context); // resolve the widget manager
            for (Class<?> provider : PROVIDERS) {                        // walk every widget shape this app ships
                if (manager.getAppWidgetIds(new ComponentName(context, provider)).length > 0) { // this shape still has a placed instance
                    Log.v(TAG, "cancelIfNothingPlaced() - " + provider.getSimpleName() + " still placed, keeping job"); // log the keep decision
                    return;                                                // at least one shape still placed, don't cancel
                }
            }
            WorkManager.getInstance(context).cancelUniqueWork(WORK_PERIODIC); // nothing placed anywhere, cancel the periodic job
            Log.d(TAG, "cancelIfNothingPlaced() - nothing placed anywhere, cancelled periodic job"); // log the cancellation
        } catch (Throwable t) {                                          // WorkManager unavailable or misconfigured
            Log.e("FuzzWidget", "cancelIfNothingPlaced failed", t);     // log the failure
        }
    }

    /**
     * Piggybacks fresh telemetry the LIVE app already has (StatusManager's
     * applyClimate()/applyDiffuserUsage()/applyStatus(), called whenever a
     * TELEM_CLIMATE/TELEM_DIFFUSER_USAGE/TELEM_STATUS frame actually
     * arrives) onto the widget's own cache/refresh path - same prefs keys
     * and same updateAllWidgets() calls WidgetUpdateWorker.doWork() uses.
     * Without this, the widget was 100% dependent on its own independent
     * periodic background fetch (WidgetStatusFetcher, a cold MQTT connect
     * from a WorkManager Worker - the flaky path this session spent a
     * while hardening) even while the user had the app open and getting
     * perfectly good data through its own already-live connection.
     * Opening the app is a far more reliable way to get a fresh reading
     * than a background fetch will ever be; this makes that opportunity
     * actually count for the widget instead of going to waste.
     *
     * Partial like WidgetUpdateWorker's own write - pass null for any
     * field not known at the call site (only one packet kind arrives at a
     * time).
     *
     * @param context     Widget host context.
     * @param tempC       Fresh temperature, or null if not known at this call site.
     * @param humPct      Fresh humidity, or null if not known at this call site.
     * @param diffuserPct Fresh diffuser percent, or null if not known at this call site.
     * @param noWater     Fresh out-of-water flag, or null if not known at this call site.
     * @param transport   "WIFI" or "CLOUD" - which link the live app is
     *                    currently using (Main._UDP_Available() ? "WIFI" : "CLOUD"),
     *                    not necessarily which link THIS specific packet
     *                    arrived over, but the two agree in every case that
     *                    matters (the app doesn't run both at once).
     * @returns void — updates the cache and refreshes both widget shapes.
     */
    static void pushLiveUpdate(Context context, Integer tempC, Integer humPct, Integer diffuserPct, Boolean noWater, String transport) { // pushes live app telemetry into widget cache
        try {
            SharedPreferences.Editor editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit(); // open the cache prefs for editing
            if (tempC != null)       editor.putInt(KEY_TEMP, tempC);     // cache temperature if provided
            if (humPct != null)      editor.putInt(KEY_HUM, humPct);     // cache humidity if provided
            if (diffuserPct != null) editor.putInt(KEY_DIFFUSER_PCT, diffuserPct); // cache diffuser percent if provided
            if (noWater != null)     editor.putBoolean(KEY_NO_WATER, noWater); // cache out-of-water flag if provided
            if (transport != null)   editor.putString(KEY_TRANSPORT, transport); // cache transport if provided
            editor.putLong(KEY_LAST_UPDATE, System.currentTimeMillis()); // stamp this as a fresh update
            // A live, successful packet is unambiguous proof the link works
            // right now - clears any stale "Error" state left over from a
            // previous failed background fetch, same as a successful
            // WidgetUpdateWorker run would.
            editor.putBoolean(KEY_LAST_FETCH_FAILED, false);            // clear any stale failure flag
            editor.apply();                                              // commit the cache update asynchronously
            FuzzWidgetProvider.updateAllWidgets(context);                 // refresh every placed 4x1 strip instance
            FuzzWidgetStackProvider.updateAllWidgets(context);            // refresh every placed 1x4 stack instance
        } catch (Throwable t) {                                          // prefs/widget update failure
            Log.e("FuzzWidget", "pushLiveUpdate failed", t);             // log the failure
        }
    }

    /**
     * Enqueues a one-off widget refresh fetch. Call from
     * onReceive(ACTION_REFRESH) after pushing the "Refreshing..." state -
     * enqueues the one-off fetch that actually refreshes both providers
     * (see WidgetUpdateWorker).
     *
     * @param context Widget host context.
     * @returns void — enqueues the one-off job as a side effect.
     */
    static void triggerManualRefresh(Context context) {              // enqueues a one-off widget refresh fetch
        try {
            OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(WidgetUpdateWorker.class) // one-off refresh job
                    .setConstraints(NETWORK_CONSTRAINTS)                 // require a real network before running
                    .build();                                             // build the request
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_MANUAL, ExistingWorkPolicy.REPLACE, request); // enqueue, replacing any pending manual job
            Log.d(TAG, "triggerManualRefresh() enqueued (REPLACE)");    // log the enqueue
        } catch (Throwable t) {                                          // WorkManager unavailable or misconfigured
            Log.e("FuzzWidget", "triggerManualRefresh failed", t);      // log the failure
        }
    }

    private static final int REFILL_LOW_THRESHOLD = 20;              // refill percent at/below which the diffuser starts reading "REF" (yellow warning)
    private static final int REFILL_CRITICAL_THRESHOLD = 5;          // refill percent at/below which "REF" turns red

    /**
     * Shared by both providers' buildViews(): tints the diffuser icon and
     * sets its accompanying text for the current state - out of water
     * (blue, text forced to "REF") takes priority over a low refill
     * percent (yellow/red, text replaced with "REF"), which in turn
     * overrides the normal violet/percent look. setColorFilter is a
     * genuine RemoteViews-safe reflective call (single-int-arg, matches
     * ImageView.setColorFilter(int)) - that's how a static XML
     * android:tint gets overridden at runtime.
     *
     * Below REFILL_LOW_THRESHOLD the diffuser still has water, so "REF"
     * shows yellow (heads-up) rather than red; red is reserved for
     * REFILL_CRITICAL_THRESHOLD, when a refill is actually needed soon.
     *
     * The OOW branch does NOT show the cached percent, even though it's
     * numerically available: the firmware resets its usage accumulator
     * the moment OOW is actually detected (see
     * StatusManager.applyDiffuserUsage()'s matching note), so pct reads
     * as "nearly full" right when the diffuser most needs a refill -
     * showing it here would read as "100%, plenty of time" right next to
     * an icon saying the opposite.
     *
     * @param views   The RemoteViews being built.
     * @param iconId  The diffuser ImageView's id (widget_diffuser_icon / widget_stack_diffuser_icon).
     * @param textId  The accompanying value TextView's id.
     * @param ctx     For resolving the color resources to actual ARGB ints.
     * @param pct     Cached refill percent, or Integer.MIN_VALUE if unknown.
     * @param noWater Cached "board reports NO_WATER" flag.
     * @returns void — updates {@code views} in place.
     */
    static void applyDiffuserState(RemoteViews views, int iconId, int textId, Context ctx, int pct, boolean noWater) { // tints diffuser icon/text for widget state
        int colorRes;                                                     // resolved icon tint resource for this state
        String text;                                                      // resolved accompanying label text
        if (noWater) {                                                     // out-of-water takes priority over everything
            colorRes = R.color.status_no_water_blue;                       // OOW blue tint
            text = "REF";                                                  // forced refill label, no percent shown
        } else if (pct != Integer.MIN_VALUE && pct <= REFILL_CRITICAL_THRESHOLD) { // critically low refill percent
            colorRes = R.color.status_off_red;                             // red critical tint
            text = "REF";                                                  // refill label instead of percent
        } else if (pct != Integer.MIN_VALUE && pct <= REFILL_LOW_THRESHOLD) { // low but not critical refill percent
            colorRes = R.color.status_ready_yellow;                        // yellow heads-up tint
            text = "REF";                                                  // refill label instead of percent
        } else {                                                            // normal or unknown state
            colorRes = R.color.status_parfum_violet;                       // normal violet tint
            text = (pct == Integer.MIN_VALUE) ? "--%" : pct + "%";        // placeholder or actual percent
        }
        views.setInt(iconId, "setColorFilter", ContextCompat.getColor(ctx, colorRes)); // apply the resolved tint via the reflective RemoteViews call
        views.setTextViewText(textId, text);                              // apply the resolved label text
    }
}

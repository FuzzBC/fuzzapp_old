package com.fuzz.colors;

/*
 * ============================================================
 *  WidgetScheduling.java
 * ============================================================
 *  Shared background-refresh plumbing for every widget this app ships
 *  (currently FuzzWidgetProvider - 4x1 strip - and FuzzWidgetStackProvider
 *  - 1x3 stack). They're just two different shapes of the same data, so
 *  they share one SharedPreferences cache and exactly one periodic
 *  WorkManager job - not one job per provider, which would double the
 *  network/battery cost for no benefit and require its own coordination
 *  to avoid two fetches racing each other.
 *
 *  Centralised here rather than duplicated per-provider so onEnabled()/
 *  onDisabled() from either one can't drift out of sync with each other -
 *  in particular cancelIfNothingPlaced() has to check BOTH providers'
 *  placed instances before actually cancelling, since removing widget
 *  type A while type B is still on a home screen must not kill B's
 *  refreshes.
 * ============================================================
 */

import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.widget.RemoteViews;

import androidx.core.content.ContextCompat;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.util.concurrent.TimeUnit;

final class WidgetScheduling {
    private WidgetScheduling() { }

    private static final String TAG = "WIDGET_SCHED";

    // ---- Shared data cache (written by WidgetUpdateWorker, read by both providers) ----
    static final String PREFS_NAME       = "FuZz_Widget";
    static final String KEY_TEMP         = "temp";
    static final String KEY_HUM          = "hum";
    static final String KEY_DIFFUSER_PCT = "diffuserPct";
    static final String KEY_NO_WATER     = "diffuserNoWater";   // true only while the board's 's' packet reports STS_Diffuser.NO_WATER
    static final String KEY_TRANSPORT    = "transport";   // "WIFI" or "CLOUD" - see WidgetStatusFetcher.Result
    static final String KEY_LAST_UPDATE  = "lastUpdateMillis";
    /** true when the most recent fetch attempt got nothing back from either transport (WidgetStatusFetcher.fetch() returned null) - the values above are stale, not fresh. Cleared the next time a fetch actually succeeds. */
    static final String KEY_LAST_FETCH_FAILED = "lastFetchFailed";
    /** Human-readable reason the last fetch failed (WidgetStatusFetcher.lastFailReason) - shown in the Term console when Main.onCreate() finds KEY_LAST_FETCH_FAILED set. Stale/meaningless whenever that flag is false. */
    static final String KEY_LAST_FETCH_ERROR_DETAIL = "lastFetchErrorDetail";
    /** "Mark as read": true once Main.onCreate() has already shown THIS failure in TERM once, so opening the app again while nothing new has happened doesn't jump to TERM/reprint every single time. WidgetUpdateWorker clears it back to false every time it records a fresh failure (see its doWork()), so a NEW failure after an old one was acked still shows. */
    static final String KEY_LAST_FETCH_ERROR_ACKED = "lastFetchErrorAcked";

    /** Broadcast either provider's refresh icon sends back to itself. */
    static final String ACTION_REFRESH = "com.fuzz.colors.ACTION_WIDGET_REFRESH";

    private static final String WORK_PERIODIC = "fuzz_widget_periodic_refresh";
    private static final String WORK_MANUAL   = "fuzz_widget_manual_refresh";
    private static final long   PERIODIC_MINUTES = 30;   // WorkManager's own floor is 15 - 30 matches the "every 15/30 min" ask at the gentler end, battery-wise

    /** Every widget provider class this app ships - checked by cancelIfNothingPlaced() before it tears down the shared job. */
    private static final Class<?>[] PROVIDERS = { FuzzWidgetProvider.class, FuzzWidgetStackProvider.class };

    /** Required on both work requests below - without it, WorkManager can start doWork() the instant the OS thinks a network MIGHT be coming up (e.g. right as WiFi is still associating/getting an IP), which is exactly the kind of half-ready connectivity a cold TLS handshake to the MQTT broker doesn't survive - a very plausible source of the "MqttException - Connection lost" seen in practice even right after a fetch that should have had WiFi. CONNECTED makes WorkManager wait for an actual usable network first. */
    private static final Constraints NETWORK_CONSTRAINTS = new Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build();

    /** Call from onEnabled() - idempotent (KEEP policy), safe to call from either provider regardless of what's already running. */
    static void ensurePeriodicRefresh(Context context) {
        try {
            PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                    WidgetUpdateWorker.class, PERIODIC_MINUTES, TimeUnit.MINUTES)
                    .setConstraints(NETWORK_CONSTRAINTS)
                    .build();
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    WORK_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request);
            Log.d(TAG, "ensurePeriodicRefresh() enqueued (KEEP), every " + PERIODIC_MINUTES + " min");
        } catch (Throwable t) {
            Log.e("FuzzWidget", "ensurePeriodicRefresh failed", t);
        }
    }

    /** Call from MainActivity.onResume() - re-arms the periodic job, but only when at least one FuZz widget is actually placed on a home screen (mirrors cancelIfNothingPlaced()'s check, just inverted). */
    static void ensureIfAnyPlaced(Context context) {
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            for (Class<?> provider : PROVIDERS) {
                int n = manager.getAppWidgetIds(new ComponentName(context, provider)).length;
                if (n > 0) {
                    Log.d(TAG, "ensureIfAnyPlaced() - " + provider.getSimpleName() + " has " + n + " placed, arming");
                    ensurePeriodicRefresh(context);
                    return;
                }
            }
            Log.v(TAG, "ensureIfAnyPlaced() - nothing placed, leaving job alone");
        } catch (Throwable t) {
            Log.e("FuzzWidget", "ensureIfAnyPlaced failed", t);
        }
    }

    /** Call from onDisabled() - only actually cancels once every provider reports zero placed instances. */
    static void cancelIfNothingPlaced(Context context) {
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            for (Class<?> provider : PROVIDERS) {
                if (manager.getAppWidgetIds(new ComponentName(context, provider)).length > 0) {
                    Log.v(TAG, "cancelIfNothingPlaced() - " + provider.getSimpleName() + " still placed, keeping job");
                    return;
                }
            }
            WorkManager.getInstance(context).cancelUniqueWork(WORK_PERIODIC);
            Log.d(TAG, "cancelIfNothingPlaced() - nothing placed anywhere, cancelled periodic job");
        } catch (Throwable t) {
            Log.e("FuzzWidget", "cancelIfNothingPlaced failed", t);
        }
    }

    /**
     * Piggyback fresh telemetry the LIVE app already has (StatusManager's
     * applyClimate()/applyDiffuserUsage()/applyStatus(), called whenever a
     * TELEM_CLIMATE/TELEM_DIFFUSER_USAGE/TELEM_STATUS frame actually arrives)
     * onto the widget's own cache/refresh path - same prefs keys and same
     * updateAllWidgets() calls WidgetUpdateWorker.doWork() uses. Without
     * this, the widget was 100% dependent on its own independent periodic
     * background fetch (WidgetStatusFetcher, a cold MQTT connect from a
     * WorkManager Worker - the flaky path this session spent a while
     * hardening) even while the user had the app open and getting perfectly
     * good data through its own already-live connection. Opening the app is
     * a far more reliable way to get a fresh reading than a background
     * fetch will ever be; this makes that opportunity actually count for
     * the widget instead of going to waste.
     *
     * Partial like WidgetUpdateWorker's own write - pass null for any field
     * not known at the call site (only one packet kind arrives at a time).
     *
     * @param transport "WIFI" or "CLOUD" - which link the live app is
     *                   currently using (Main._UDP_Available() ? "WIFI" : "CLOUD"),
     *                   not necessarily which link THIS specific packet
     *                   arrived over, but the two agree in every case that
     *                   matters (the app doesn't run both at once).
     */
    static void pushLiveUpdate(Context context, Integer tempC, Integer humPct, Integer diffuserPct, Boolean noWater, String transport) {
        try {
            SharedPreferences.Editor editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit();
            if (tempC != null)       editor.putInt(KEY_TEMP, tempC);
            if (humPct != null)      editor.putInt(KEY_HUM, humPct);
            if (diffuserPct != null) editor.putInt(KEY_DIFFUSER_PCT, diffuserPct);
            if (noWater != null)     editor.putBoolean(KEY_NO_WATER, noWater);
            if (transport != null)   editor.putString(KEY_TRANSPORT, transport);
            editor.putLong(KEY_LAST_UPDATE, System.currentTimeMillis());
            // A live, successful packet is unambiguous proof the link works
            // right now - clears any stale "Error" state left over from a
            // previous failed background fetch, same as a successful
            // WidgetUpdateWorker run would.
            editor.putBoolean(KEY_LAST_FETCH_FAILED, false);
            editor.apply();
            FuzzWidgetProvider.updateAllWidgets(context);
            FuzzWidgetStackProvider.updateAllWidgets(context);
        } catch (Throwable t) {
            Log.e("FuzzWidget", "pushLiveUpdate failed", t);
        }
    }

    /** Call from onReceive(ACTION_REFRESH) after pushing the "Refreshing…" state - enqueues the one-off fetch that actually refreshes both providers (see WidgetUpdateWorker). */
    static void triggerManualRefresh(Context context) {
        try {
            OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(WidgetUpdateWorker.class)
                    .setConstraints(NETWORK_CONSTRAINTS)
                    .build();
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_MANUAL, ExistingWorkPolicy.REPLACE, request);
            Log.d(TAG, "triggerManualRefresh() enqueued (REPLACE)");
        } catch (Throwable t) {
            Log.e("FuzzWidget", "triggerManualRefresh failed", t);
        }
    }

    /** Refill percent at/below which the diffuser starts reading "REF" (yellow warning) - still has water, just getting low. */
    private static final int REFILL_LOW_THRESHOLD = 20;

    /** Refill percent at/below which "REF" turns red - actually needs a refill now, not just a heads-up. */
    private static final int REFILL_CRITICAL_THRESHOLD = 5;

    /**
     * Shared by both providers' buildViews(): tints the diffuser icon and
     * sets its accompanying text for the current state - out of water
     * (blue, text forced to "REF") takes priority over a low refill percent
     * (yellow/red, text replaced with "REF"), which in turn overrides the
     * normal violet/percent look. setColorFilter is a genuine RemoteViews-safe
     * reflective call (single-int-arg, matches ImageView.setColorFilter(int)) -
     * that's how a static XML android:tint gets overridden at runtime.
     *
     * Below REFILL_LOW_THRESHOLD the diffuser still has water, so "REF" shows
     * yellow (heads-up) rather than red; red is reserved for
     * REFILL_CRITICAL_THRESHOLD, when a refill is actually needed soon.
     *
     * The OOW branch does NOT show the cached percent, even though it's
     * numerically available: the firmware resets its usage accumulator the
     * moment OOW is actually detected (see StatusManager.applyDiffuserUsage()'s
     * matching note), so pct reads as "nearly full" right when the diffuser
     * most needs a refill - showing it here would read as "100%, plenty of
     * time" right next to an icon saying the opposite.
     *
     * @param views    The RemoteViews being built.
     * @param iconId   The diffuser ImageView's id (widget_diffuser_icon / widget_stack_diffuser_icon).
     * @param textId   The accompanying value TextView's id.
     * @param ctx      For resolving the color resources to actual ARGB ints.
     * @param pct      Cached refill percent, or Integer.MIN_VALUE if unknown.
     * @param noWater  Cached "board reports NO_WATER" flag.
     */
    static void applyDiffuserState(RemoteViews views, int iconId, int textId, Context ctx, int pct, boolean noWater) {
        int colorRes;
        String text;
        if (noWater) {
            colorRes = R.color.status_no_water_blue;
            text = "REF";
        } else if (pct != Integer.MIN_VALUE && pct <= REFILL_CRITICAL_THRESHOLD) {
            colorRes = R.color.status_off_red;
            text = "REF";
        } else if (pct != Integer.MIN_VALUE && pct <= REFILL_LOW_THRESHOLD) {
            colorRes = R.color.status_ready_yellow;
            text = "REF";
        } else {
            colorRes = R.color.status_parfum_violet;
            text = (pct == Integer.MIN_VALUE) ? "--%" : pct + "%";
        }
        views.setInt(iconId, "setColorFilter", ContextCompat.getColor(ctx, colorRes));
        views.setTextViewText(textId, text);
    }
}

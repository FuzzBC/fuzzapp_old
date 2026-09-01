package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        FuzzWidgetProvider.java
 * Description: Home-screen widget (4x1 strip): temp / hum / diffuser
 *              refill % on one row + a connection icon (local WiFi vs MQTT
 *              cloud), refreshed by WidgetUpdateWorker (WorkManager
 *              periodic job - see WidgetScheduling, shared with
 *              FuzzWidgetStackProvider's 1x3 variant) since the OS's own
 *              updatePeriodMillis is floored at 30 min and can't go lower
 *              (see widget_fuzz_info.xml). Values are read from a small
 *              SharedPreferences cache the worker writes to - this class
 *              never talks to the board directly, see WidgetStatusFetcher
 *              for that.
 *
 *              Tapping the widget body opens the app (same as the launcher
 *              icon); tapping the small refresh glyph instead fires
 *              ACTION_REFRESH back at this same receiver, which flips
 *              every placed instance to a "Refreshing..." state
 *              immediately and kicks a one-off fetch - the network round
 *              trip itself can take a few seconds (see
 *              WidgetStatusFetcher's timeouts), and a widget that just
 *              sits there after being tapped reads as broken rather than
 *              "working on it".
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.app.PendingIntent;                                     // click intents for open-app and refresh actions
import android.appwidget.AppWidgetManager;                            // updates/queries placed widget instances
import android.appwidget.AppWidgetProvider;                           // base class this widget receiver extends
import android.content.ComponentName;                                 // identifies this widget provider for id lookups
import android.content.Context;                                       // Android context for services/prefs
import android.content.Intent;                                        // open-app and refresh broadcast intents
import android.content.SharedPreferences;                             // cached telemetry read by buildViews()
import android.os.Build;                                              // SDK version check for PendingIntent immutability flag
import android.util.Log;                                              // diagnostic logging throughout the lifecycle
import android.widget.RemoteViews;                                    // the widget's remote view tree

import androidx.core.content.ContextCompat;                           // resolves color resources for widget text

public class FuzzWidgetProvider extends AppWidgetProvider {          // 4x1 strip home-screen widget

    private static final String TAG = "WIDGET_STRIP";                // log tag for this class

    /**
     * Called by the system to refresh one or more placed widget instances.
     *
     * @param context   Widget host context.
     * @param manager   AppWidgetManager for updating instances.
     * @param widgetIds Ids of the instances to refresh.
     * @returns void — re-arms the periodic job and updates each instance.
     */
    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] widgetIds) { // system-triggered refresh of placed widgets
        // Re-affirms the periodic job (idempotent, KEEP policy) on every system-triggered
        // update, not just the one-time onEnabled() transition - the OS (Doze, OEM battery
        // managers, "unused apps" hibernation) can silently drop the WorkManager job, and
        // onEnabled() alone never notices, leaving the widget stuck showing stale data.
        Log.d(TAG, "onUpdate(" + widgetIds.length + " widgets)");       // log the update trigger and widget count
        WidgetScheduling.ensurePeriodicRefresh(context);                // re-arm the periodic refresh job defensively
        for (int id : widgetIds) _safeUpdate(context, manager, id, false); // refresh every placed instance
    }

    /**
     * Called once when the first widget instance is placed.
     *
     * @param context Widget host context.
     * @returns void — arms the periodic refresh job.
     */
    @Override
    public void onEnabled(Context context) {                        // fires when the first instance is placed
        Log.d(TAG, "onEnabled()");                                     // log the enable event
        WidgetScheduling.ensurePeriodicRefresh(context);                // arm the periodic refresh job
    }

    /**
     * Called once when the last widget instance is removed.
     *
     * @param context Widget host context.
     * @returns void — cancels the periodic job if nothing remains placed.
     */
    @Override
    public void onDisabled(Context context) {                       // fires when the last instance is removed
        Log.d(TAG, "onDisabled()");                                    // log the disable event
        WidgetScheduling.cancelIfNothingPlaced(context);                // cancel the periodic job if no widgets remain
    }

    /**
     * Handles all broadcasts to this provider, including the custom
     * ACTION_REFRESH sent by the widget's own refresh glyph.
     *
     * @param context Widget host context.
     * @param intent  The received broadcast intent.
     * @returns void — triggers a manual refresh if ACTION_REFRESH was received.
     */
    @Override
    public void onReceive(Context context, Intent intent) {         // handles ACTION_REFRESH, triggers manual fetch
        super.onReceive(context, intent);                              // let AppWidgetProvider handle standard actions first
        if (!WidgetScheduling.ACTION_REFRESH.equals(intent.getAction())) return; // ignore anything but our own refresh action
        Log.d(TAG, "onReceive(ACTION_REFRESH)");                       // log the manual refresh trigger

        AppWidgetManager manager = AppWidgetManager.getInstance(context); // resolve the widget manager
        int[] ids = manager.getAppWidgetIds(new ComponentName(context, FuzzWidgetProvider.class)); // every placed instance of this widget
        for (int id : ids) _safeUpdate(context, manager, id, true);   // "Refreshing…" immediately, values unchanged

        WidgetScheduling.triggerManualRefresh(context);                 // kick a one-off background fetch
    }

    /**
     * Called by WidgetUpdateWorker once a fetch attempt finishes, to push
     * the fresh (or still-stale) cache onto every placed instance.
     *
     * @param context Widget host context.
     * @returns void — refreshes every placed instance.
     */
    static void updateAllWidgets(Context context) {                  // pushes cached data to every placed instance
        AppWidgetManager manager = AppWidgetManager.getInstance(context); // resolve the widget manager
        int[] ids = manager.getAppWidgetIds(new ComponentName(context, FuzzWidgetProvider.class)); // every placed instance of this widget
        Log.v(TAG, "updateAllWidgets(" + ids.length + " placed)");     // verbose log of the refresh sweep
        for (int id : ids) _safeUpdate(context, manager, id, false);  // refresh every placed instance
    }

    /**
     * updateAppWidget(), guarded: any exception building/pushing the real
     * views falls back to a bare-bones RemoteViews showing the error
     * instead of letting the widget host render its own generic "broken
     * widget" placeholder - much easier to see what actually went wrong
     * from a screenshot, and the widget never just goes blank.
     *
     * @param context    Widget host context.
     * @param manager    AppWidgetManager for updating the instance.
     * @param widgetId   Id of the instance to update.
     * @param refreshing True to show the "Refreshing..." state instead of cached values.
     * @returns void — updates the widget instance, falling back to an error view on failure.
     */
    private static void _safeUpdate(Context context, AppWidgetManager manager, int widgetId, boolean refreshing) { // guarded widget update with error fallback
        try {
            manager.updateAppWidget(widgetId, buildViews(context, refreshing)); // build and push the real widget views
        } catch (Throwable t) {                                         // anything went wrong building/pushing the views
            Log.e("FuzzWidget", "buildViews() failed for widget " + widgetId, t); // log the failure with stack trace
            RemoteViews fallback = new RemoteViews(context.getPackageName(), android.R.layout.simple_list_item_1); // minimal fallback layout
            fallback.setTextViewText(android.R.id.text1, "FuZz widget error: " + t.getClass().getSimpleName()); // show the failure type
            manager.updateAppWidget(widgetId, fallback);                // push the fallback view instead
        }
    }

    /**
     * Builds this widget's RemoteViews tree from the cached telemetry.
     *
     * @param context    Widget host context.
     * @param refreshing True to show the "Refreshing..." state instead of the cached timestamp.
     * @returns The built RemoteViews tree.
     */
    private static RemoteViews buildViews(Context context, boolean refreshing) { // builds RemoteViews from cached telemetry
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_fuzz_strip); // inflate the 4x1 strip layout
        SharedPreferences prefs = context.getSharedPreferences(WidgetScheduling.PREFS_NAME, Context.MODE_PRIVATE); // open the widget cache prefs

        int temp = prefs.getInt(WidgetScheduling.KEY_TEMP, Integer.MIN_VALUE); // cached temperature, sentinel if unknown
        int hum  = prefs.getInt(WidgetScheduling.KEY_HUM, Integer.MIN_VALUE); // cached humidity, sentinel if unknown
        int pct  = prefs.getInt(WidgetScheduling.KEY_DIFFUSER_PCT, Integer.MIN_VALUE); // cached diffuser refill percent, sentinel if unknown
        boolean noWater = prefs.getBoolean(WidgetScheduling.KEY_NO_WATER, false); // cached out-of-water flag
        String transport = prefs.getString(WidgetScheduling.KEY_TRANSPORT, null); // cached transport used for the last successful fetch
        long lastUpdate  = prefs.getLong(WidgetScheduling.KEY_LAST_UPDATE, 0L); // timestamp of the last successful update
        boolean lastFetchFailed = prefs.getBoolean(WidgetScheduling.KEY_LAST_FETCH_FAILED, false); // whether the most recent fetch attempt failed

        views.setTextViewText(R.id.widget_temp, temp == Integer.MIN_VALUE ? "--°" : temp + "°c"); // temperature text, placeholder if unknown
        views.setTextViewText(R.id.widget_hum,  hum  == Integer.MIN_VALUE ? "--%" : hum + "%");   // humidity text, placeholder if unknown
        WidgetScheduling.applyDiffuserState(views, R.id.widget_diffuser_icon, R.id.widget_diffuser, context, pct, noWater); // apply diffuser icon/text state
        // ic_wifi_4 (bars glyph, same as the in-app WiFi indicator) vs
        // ic_widget_cloud - picked for how distinct their SHAPES are at a
        // glance; ic_arduino (a chip glyph) used to sit here but didn't
        // read as "WiFi" to anyone glancing at the widget.
        // Both the real icon AND its offset shadow copy (see the icon's
        // FrameLayout wrapper) must switch together - otherwise the
        // shadow keeps showing the OLD shape underneath the new one
        // (e.g. wifi-bars shadow behind a cloud icon) and it looks like
        // two different icons stacked on top of each other.
        int connIconRes = "CLOUD".equals(transport) ? R.drawable.ic_widget_cloud : R.drawable.ic_wifi_4; // pick icon by last-used transport
        views.setImageViewResource(R.id.widget_conn_icon, connIconRes); // apply the real connection icon
        views.setImageViewResource(R.id.widget_conn_icon_shadow, connIconRes); // apply the matching shadow icon

        // "Error" takes priority over "Refreshing…" only in the sense that
        // a manual tap always shows "Refreshing…" first (see onReceive()) -
        // by the time this runs from the worker's actual result, refreshing
        // is always false, so the two never really compete. Left stale
        // temp/hum/diffuser numbers on screen next to "Error" is deliberate:
        // it tells you those numbers might be old without hiding them.
        if (refreshing) {                                                // manual refresh just triggered, still in flight
            views.setTextViewText(R.id.widget_last_update, context.getString(R.string.widget_refreshing)); // show refreshing text
            views.setTextColor(R.id.widget_last_update, ContextCompat.getColor(context, R.color.widget_text_color)); // normal text color
        } else if (lastFetchFailed) {                                    // most recent fetch attempt failed
            views.setTextViewText(R.id.widget_last_update, context.getString(R.string.widget_error)); // show error text
            views.setTextColor(R.id.widget_last_update, ContextCompat.getColor(context, R.color.status_off_red)); // red error color
        } else {                                                          // normal state: show the last successful update time
            views.setTextViewText(R.id.widget_last_update, context.getString(R.string.widget_updated_fmt, _formatTime(lastUpdate))); // formatted "Updated HH:mm" text
            views.setTextColor(R.id.widget_last_update, ContextCompat.getColor(context, R.color.widget_text_color)); // normal text color
        }

        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0); // required immutability flag on API 23+

        // Tap the widget body -> open the app, same as the launcher icon.
        Intent openApp = new Intent(context, MainActivity.class);       // intent to launch MainActivity
        openApp.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP); // launch cleanly from outside an activity context
        views.setOnClickPendingIntent(R.id.widget_root,
                PendingIntent.getActivity(context, 0, openApp, flags)); // wire the whole widget body to open the app

        // Tap the refresh glyph -> ACTION_REFRESH back at this receiver (handled in onReceive() above), not the open-app intent above.
        Intent refresh = new Intent(context, FuzzWidgetProvider.class); // intent targeting this same provider
        refresh.setAction(WidgetScheduling.ACTION_REFRESH);              // tag it with the refresh action
        views.setOnClickPendingIntent(R.id.widget_refresh_btn,
                PendingIntent.getBroadcast(context, 0, refresh, flags)); // wire the refresh glyph to send this broadcast

        return views;                                                    // return the fully built widget views
    }

    /**
     * Formats a timestamp as HH:mm.
     *
     * @param millis Epoch milliseconds, or &lt;= 0 for "never updated".
     * @returns The formatted time string, or "--:--" if {@code millis <= 0}.
     */
    private static String _formatTime(long millis) {                // formats a timestamp as HH:mm
        if (millis <= 0) return "--:--";                                // never updated yet
        return new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(new java.util.Date(millis)); // format as local HH:mm
    }
}

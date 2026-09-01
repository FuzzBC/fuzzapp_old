package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.app.DownloadManager;                                   // downloads the update APK and reports its status
import android.content.BroadcastReceiver;                             // receives the download-complete system broadcast
import android.content.Context;                                       // Android context for services/broadcasts
import android.content.Intent;                                        // download-complete broadcast intent, install intent
import android.content.IntentFilter;                                  // filters the download-complete broadcast receiver
import android.database.Cursor;                                       // download status query result cursor
import android.net.Uri;                                               // download URLs and content:// file URIs
import android.os.Environment;                                        // download directory constant
import android.os.Handler;                                            // schedules polling on the main thread
import android.os.Looper;                                             // main-thread looper for the poll handler
import android.util.Log;                                              // diagnostic logging throughout the download/install flow

import androidx.core.content.ContextCompat;                           // registers the broadcast receiver with export flags

/**
 * File:        UpdateInstaller.java
 * Description: Downloads an update APK via DownloadManager, reporting live
 *              progress (percent/bytes/speed) to a listener, and hands the
 *              finished file to the system installer via
 *              DownloadManager.getUriForDownloadedFile() - a content://
 *              URI backed by the DownloadProvider itself, so no
 *              FileProvider/manifest &lt;provider&gt; is needed to share it.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class UpdateInstaller {                                        // downloads and installs an update APK

    private static final String TAG = "UPDATE_INSTALLER";            // log tag for this class
    private static final long POLL_MS = 400;                          // download-status poll interval, ms

    public interface ProgressListener {                               // reports download progress/outcome
        /** percent 0-100 (-1 if not yet known); speedBps in bytes/sec (0 if not yet known). */
        void onProgress(int percent, long downloaded, long total, double speedBps); // fired on every poll tick
        void onComplete();                                              // fired once the download finished and install was prompted
        void onFailed(String reason);                                  // fired if the download or install prompt failed
    }

    private final Context appCtx;                                     // application context, avoids leaking an Activity
    private final Handler mainHandler = new Handler(Looper.getMainLooper()); // schedules polling on the main thread
    private long downloadId = -1;                                     // DownloadManager's id for the in-flight download
    private BroadcastReceiver receiver;                               // registered download-complete receiver, if any
    private ProgressListener listener;                                // current caller's progress listener
    private long lastPollBytes = 0;                                   // bytes downloaded as of the previous poll, for speed calc
    private long lastPollTime = 0;                                    // timestamp of the previous poll, for speed calc
    private final Runnable pollRunnable = this::poll;                 // reusable Runnable scheduling repeated poll() calls

    /**
     * Creates the installer bound to a context.
     *
     * @param ctx Any context; only its application context is retained.
     */
    public UpdateInstaller(Context ctx) {                            // stores the application context
        this.appCtx = ctx.getApplicationContext();                     // avoid leaking the passed-in context (e.g. an Activity)
    }

    /**
     * Enqueues an APK download via DownloadManager and starts polling for
     * progress.
     *
     * @param apkUrl      URL of the APK to download.
     * @param versionTag  Version tag, used in the file name and notification title.
     * @param listener    Receives progress/completion/failure callbacks.
     * @returns void — starts the download and polling as a side effect.
     */
    public void download(String apkUrl, String versionTag, ProgressListener listener) { // enqueues APK download via DownloadManager
        this.listener = listener;                                       // store the caller's listener
        DownloadManager dm = (DownloadManager) appCtx.getSystemService(Context.DOWNLOAD_SERVICE); // system download service
        if (dm == null) {                                                // service unavailable on this device
            if (listener != null) listener.onFailed("DownloadManager unavailable"); // report failure immediately
            return;                                                      // nothing further to do
        }

        String fileName = "FuZzLED_" + versionTag + ".apk";            // destination file name, versioned
        DownloadManager.Request req = new DownloadManager.Request(Uri.parse(apkUrl)) // build the download request
                .setTitle("FuZz LED " + versionTag)                     // notification title
                .setDescription("Downloading update...")                // notification description
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED) // show notification, keep it after completion
                .setDestinationInExternalFilesDir(appCtx, Environment.DIRECTORY_DOWNLOADS, fileName) // save into the app's own external Downloads dir
                .setMimeType("application/vnd.android.package-archive"); // declare the APK MIME type

        registerReceiver();                                              // listen for the download-complete broadcast
        downloadId = dm.enqueue(req);                                   // start the download, remember its id
        Log.d(TAG, "download() enqueued id=[" + downloadId + "] url=[" + apkUrl + "] file=[" + fileName + "]"); // log the enqueue
        lastPollBytes = 0;                                               // reset speed-calc baseline
        lastPollTime = System.currentTimeMillis();                      // reset speed-calc baseline timestamp
        mainHandler.postDelayed(pollRunnable, POLL_MS);                 // schedule the first progress poll
    }

    /**
     * Aborts the in-flight download; safe to call even if it already
     * finished.
     *
     * @returns void — stops polling and removes the download as a side effect.
     */
    public void cancel() {                                             // aborts the in-flight download
        mainHandler.removeCallbacks(pollRunnable);                      // stop any scheduled poll
        unregister();                                                    // stop listening for the completion broadcast
        if (downloadId != -1) {                                          // a download was actually started
            DownloadManager dm = (DownloadManager) appCtx.getSystemService(Context.DOWNLOAD_SERVICE); // system download service
            if (dm != null) dm.remove(downloadId);                       // remove the download and its partial file
        }
        listener = null;                                                 // drop the listener reference
    }

    /**
     * Polls DownloadManager for the current download's status and reports
     * progress, rescheduling itself until the download finishes or fails.
     *
     * @returns void — invokes {@code listener} callbacks and reschedules as needed.
     */
    private void poll() {                                              // polls DownloadManager for progress/status
        if (downloadId == -1) return;                                   // no download in flight
        DownloadManager dm = (DownloadManager) appCtx.getSystemService(Context.DOWNLOAD_SERVICE); // system download service
        if (dm == null) return;                                         // nothing to query

        try (Cursor c = dm.query(new DownloadManager.Query().setFilterById(downloadId))) { // query this download's status row
            if (c == null || !c.moveToFirst()) {                        // no row yet (query not ready)
                mainHandler.postDelayed(pollRunnable, POLL_MS);          // try again on the next tick
                return;                                                   // stop this poll early
            }
            int statusIdx = c.getColumnIndex(DownloadManager.COLUMN_STATUS); // column index for status
            int soFarIdx = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR); // column index for bytes downloaded
            int totalIdx = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES); // column index for total size
            int status = statusIdx >= 0 ? c.getInt(statusIdx) : -1;     // current download status
            long downloaded = soFarIdx >= 0 ? c.getLong(soFarIdx) : 0;  // bytes downloaded so far
            long total = totalIdx >= 0 ? c.getLong(totalIdx) : -1;      // total expected bytes, -1 if unknown

            if (status == DownloadManager.STATUS_FAILED) {               // download failed outright
                int reasonIdx = c.getColumnIndex(DownloadManager.COLUMN_REASON); // column index for failure reason
                int reason = reasonIdx >= 0 ? c.getInt(reasonIdx) : -1; // failure reason code
                Log.d(TAG, "poll() STATUS_FAILED reason=[" + reason + "]"); // log the failure
                if (listener != null) listener.onFailed("Download failed (reason " + reason + ")"); // report failure to listener
                return; // receiver still fires ACTION_DOWNLOAD_COMPLETE on failure too, but stop polling now
            }

            long now = System.currentTimeMillis();                      // current timestamp for speed calc
            double elapsedSec = Math.max(0.001, (now - lastPollTime) / 1000.0); // elapsed seconds since last poll, floor to avoid divide-by-zero
            double speedBps = Math.max(0, downloaded - lastPollBytes) / elapsedSec; // bytes/sec since last poll
            lastPollBytes = downloaded;                                  // update speed-calc baseline
            lastPollTime = now;                                          // update speed-calc baseline timestamp

            int percent = total > 0 ? (int) ((downloaded * 100L) / total) : -1; // percent complete, -1 if total unknown
            Log.v(TAG, "poll() status=[" + status + "] " + downloaded + "/" + total + " (" + percent + "%) " + (long) speedBps + " B/s"); // verbose progress log
            if (listener != null) listener.onProgress(percent, downloaded, total, speedBps); // report progress to listener

            if (status != DownloadManager.STATUS_SUCCESSFUL) {           // download still in progress
                mainHandler.postDelayed(pollRunnable, POLL_MS);          // schedule the next poll
            }
            // on STATUS_SUCCESSFUL, stop polling - the completion broadcast (below) drives onComplete()/install
        }
    }

    /**
     * Registers the download-complete broadcast receiver.
     *
     * @returns void — registers {@code receiver} as a side effect.
     */
    private void registerReceiver() {                                 // registers download-complete broadcast receiver
        receiver = new BroadcastReceiver() {                            // fires when any DownloadManager download completes
            @Override
            public void onReceive(Context c, Intent intent) {           // broadcast callback
                long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1); // id of the download that just completed
                if (id != downloadId) return;                            // ignore unrelated downloads
                unregister();                                             // stop listening, this download is done
                mainHandler.removeCallbacks(pollRunnable);                // stop any further polling
                boolean installed = promptInstall();                     // attempt to launch the system installer
                Log.d(TAG, "download complete broadcast id=[" + id + "] installPrompted=[" + installed + "]"); // log the outcome
                if (listener != null) {                                   // a listener is still registered
                    if (installed) listener.onComplete();                 // report success if the installer was launched
                    else listener.onFailed("Download did not complete successfully"); // report failure otherwise
                }
            }
        };
        // ACTION_DOWNLOAD_COMPLETE is sent by the system's DownloadManager
        // service (a different process/UID), not by this app itself - it
        // needs RECEIVER_EXPORTED or it's silently never delivered (no
        // error, the receiver just never fires). Harmless to export: the
        // handler already ignores anything whose id doesn't match our own
        // in-flight downloadId.
        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE); // filter for the download-complete action
        ContextCompat.registerReceiver(appCtx, receiver, filter, ContextCompat.RECEIVER_EXPORTED); // register with export flag required for system broadcasts
    }

    /**
     * Launches the system installer intent for the downloaded APK.
     *
     * @returns True if the installer intent was launched.
     */
    private boolean promptInstall() {                                 // launches system installer intent for downloaded APK
        DownloadManager dm = (DownloadManager) appCtx.getSystemService(Context.DOWNLOAD_SERVICE); // system download service
        if (dm == null) return false;                                   // can't resolve the file without the service

        Uri fileUri = dm.getUriForDownloadedFile(downloadId);           // content:// URI for the downloaded file
        if (fileUri == null) return false; // download failed/removed - nothing to install

        String mime = dm.getMimeTypeForDownloadedFile(downloadId);      // MIME type DownloadManager recorded for the file
        if (mime == null) mime = "application/vnd.android.package-archive"; // fall back to the standard APK MIME type

        Intent installIntent = new Intent(Intent.ACTION_VIEW);          // view intent, resolves to the system installer for APKs
        installIntent.setDataAndType(fileUri, mime);                    // point at the downloaded file with its MIME type
        installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK); // grant read access, launch as a new task
        appCtx.startActivity(installIntent);                            // launch the system installer
        return true;                                                     // installer intent was launched successfully
    }

    /**
     * Unregisters the download-complete broadcast receiver, if registered.
     *
     * @returns void — unregisters {@code receiver} as a side effect.
     */
    public void unregister() {                                        // unregisters the broadcast receiver
        if (receiver != null) {                                         // a receiver is currently registered
            try {
                appCtx.unregisterReceiver(receiver);                     // unregister it
            } catch (IllegalArgumentException ignored) {
                // already unregistered
            }
            receiver = null;                                             // clear the reference either way
        }
    }
}

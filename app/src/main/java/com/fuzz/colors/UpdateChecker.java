package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.content.Context;                                       // Android context for package manager access
import android.content.pm.PackageInfo;                                // holds the installed app's version info
import android.content.pm.PackageManager;                             // resolves package info, throws if app unknown
import android.os.Build;                                              // SDK version check for versionCode API selection
import android.os.Handler;                                            // posts callback results back to the main thread
import android.os.Looper;                                             // main-thread looper for the callback handler
import android.util.Log;                                              // diagnostic logging throughout the check

import org.json.JSONArray;                                            // release assets array from the GitHub API response
import org.json.JSONObject;                                           // parsed GitHub releases/latest JSON response

import java.io.BufferedReader;                                        // reads the HTTP response body line by line
import java.io.InputStream;                                           // raw response stream passed to readAll()
import java.io.InputStreamReader;                                     // decodes the response stream as UTF-8 text
import java.net.HttpURLConnection;                                    // GitHub API HTTP connection
import java.net.URL;                                                  // target API URL
import java.nio.charset.StandardCharsets;                             // UTF-8 charset for response decoding
import java.util.concurrent.ExecutorService;                          // background thread pool for the network check
import java.util.concurrent.Executors;                                // factory for the background executor

/**
 * File:        UpdateChecker.java
 * Description: Checks the public FuzzBC/fuzzapp_rmk GitHub repo for a newer
 *              version than the one currently installed, and hands back the
 *              APK asset URL to download.
 *
 *              Release tags on that repo must look like "vNN" where NN is
 *              the numeric versionCode (e.g. "v3") - this is compared
 *              directly against BuildConfig/PackageInfo versionCode,
 *              sidestepping any semantic-version string parsing.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class UpdateChecker {                                          // GitHub-releases update checker

    private static final String OWNER = "FuzzBC";                    // GitHub repo owner
    private static final String REPO  = "fuzzapp_rmk";                // GitHub repo name
    private static final String API_URL =
            "https://api.github.com/repos/" + OWNER + "/" + REPO + "/releases/latest"; // GitHub releases/latest API endpoint

    private static final ExecutorService IO = Executors.newSingleThreadExecutor(); // single background worker for the network check
    private static final Handler MAIN = new Handler(Looper.getMainLooper()); // posts callback results back to the main thread

    public interface Callback {                                       // result callback for check()
        void onUpdateAvailable(String tagName, int versionCode, String apkUrl, String releaseNotes); // a newer release exists
        void onUpToDate();                                              // installed version is current or newer
        void onError(String message);                                  // the check failed
    }

    /**
     * Queries GitHub for the latest release and reports whether a newer
     * version is available.
     *
     * @param ctx Context used to resolve the installed app's version and package.
     * @param cb  Callback receiving the result on the main thread.
     * @returns void — invokes {@code cb} asynchronously.
     */
    public static void check(Context ctx, Callback cb) {             // queries GitHub releases API for newer version
        final Context appCtx = ctx.getApplicationContext();             // use application context to avoid leaking an Activity
        Log.d("UpdateChecker", "check() starting, GET " + API_URL);     // log the outgoing request
        IO.execute(() -> {                                               // run the network call off the main thread
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(API_URL).openConnection(); // open connection to the API endpoint
                conn.setRequestProperty("Accept", "application/vnd.github+json"); // request the GitHub JSON API format
                conn.setConnectTimeout(8000);                             // 8s connect timeout
                conn.setReadTimeout(8000);                                // 8s read timeout

                int code = conn.getResponseCode();                       // fetch the HTTP status code
                Log.d("UpdateChecker", "HTTP response code: " + code);  // log the response code
                if (code != 200) {                                       // non-success response
                    postError(cb, "Update check failed (HTTP " + code + ")"); // report the HTTP failure
                    return;                                               // stop processing
                }
                String body = readAll(conn.getInputStream());           // read the full response body
                JSONObject json = new JSONObject(body);                 // parse the response as JSON
                String tagName = json.optString("tag_name", "");        // extract the release tag name
                int remoteCode = parseVersionCode(tagName);              // extract the numeric versionCode from the tag
                int localCode = getLocalVersionCode(appCtx);             // read the installed app's versionCode
                Log.d("UpdateChecker", "tag=" + tagName + " remoteCode=" + remoteCode + " localCode=" + localCode); // log the comparison inputs

                if (remoteCode <= 0 || remoteCode <= localCode) {        // tag unparseable, or already up to date
                    Log.d("UpdateChecker", "up to date (or unparseable tag) - not offering update"); // log the decision
                    postUpToDate(cb);                                     // report up-to-date
                    return;                                               // stop processing
                }

                String apkUrl = findApkUrl(json.optJSONArray("assets")); // find the .apk asset's download URL
                Log.d("UpdateChecker", "apkUrl=" + apkUrl);              // log the resolved APK URL
                if (apkUrl == null) {                                     // release has no APK asset attached
                    postError(cb, "Release " + tagName + " has no APK asset"); // report the missing-asset failure
                    return;                                               // stop processing
                }

                String notes = json.optString("body", "");               // extract the release notes/changelog body
                Log.d("UpdateChecker", "update available, posting to callback"); // log that an update was found
                postAvailable(cb, tagName, remoteCode, apkUrl, notes);   // report the available update
            } catch (Exception e) {                                       // any checked/runtime failure during the check
                Log.w("UpdateChecker", "check failed", e);                // log the failure with stack trace
                postError(cb, e.getMessage());                            // report the failure message
            } catch (Throwable t) {                                       // catch even Error subclasses, so a check never silently hangs
                Log.e("UpdateChecker", "check failed with Throwable (not Exception)", t); // log the unusual failure
                postError(cb, String.valueOf(t.getMessage()));           // report the failure message
            }
        });
    }

    /**
     * Reads the installed app's versionCode.
     *
     * @param appCtx Application context.
     * @returns The installed versionCode, or {@code Integer.MAX_VALUE} if
     *          the package can't be resolved (never offers an update in that case).
     */
    @SuppressWarnings("deprecation") // PackageInfo.versionCode is the only API available below minSdk 21's ceiling of API 28 (P), where getLongVersionCode() was introduced
    private static int getLocalVersionCode(Context appCtx) {         // reads installed app's versionCode
        try {
            PackageInfo info = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0); // resolve this app's own package info
            // versionCode here is always a small counter (see version.properties) - safe to
            // narrow the 28+ long form back to int rather than plumb a long through the caller.
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? (int) info.getLongVersionCode()                    // API 28+: use the long-form accessor, narrowed to int
                    : info.versionCode;                                  // below API 28: use the deprecated int field directly
        } catch (PackageManager.NameNotFoundException e) {
            return Integer.MAX_VALUE; // unknown -> never offer an update
        }
    }

    /**
     * Finds the .apk asset's download URL among a release's assets.
     *
     * @param assets Release assets array, may be null.
     * @returns The .apk asset's browser_download_url, or null if none found.
     */
    private static String findApkUrl(JSONArray assets) {             // finds the .apk asset download URL
        if (assets == null) return null;                               // no assets array at all
        for (int i = 0; i < assets.length(); i++) {                    // walk every release asset
            JSONObject a = assets.optJSONObject(i);                     // this asset's JSON object
            if (a == null) continue;                                    // skip malformed entries
            String name = a.optString("name", "");                     // this asset's file name
            if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) { // case-insensitive .apk extension check
                return a.optString("browser_download_url", null);       // return this asset's download URL
            }
        }
        return null;                                                    // no .apk asset found
    }

    /**
     * Extracts the numeric versionCode from a release tag. Current scheme
     * is "V&lt;versionName&gt;" (e.g. "V1.003") - the versionCode is the
     * run of digits after the last '.'. Falls back to the first digit run
     * for older-style tags (e.g. a bare "v3") so it isn't brittle if the
     * scheme changes again.
     *
     * @param tag The release tag string.
     * @returns The extracted versionCode, or -1 if none could be parsed.
     */
    private static int parseVersionCode(String tag) {                // extracts numeric versionCode from a release tag
        int lastDot = tag.lastIndexOf('.');                            // find the last '.' in the tag
        String segment = (lastDot >= 0 && lastDot < tag.length() - 1) ? tag.substring(lastDot + 1) : tag; // segment after the last dot, or the whole tag

        StringBuilder digits = new StringBuilder();                    // accumulates the leading digit run
        boolean started = false;                                        // true once digits have begun
        for (int i = 0; i < segment.length(); i++) {                   // walk each character of the segment
            char c = segment.charAt(i);                                 // this character
            if (Character.isDigit(c)) {                                 // it's a digit
                digits.append(c);                                        // append to the accumulated digit run
                started = true;                                          // mark that digits have begun
            } else if (started) {                                       // non-digit after digits already started
                break;                                                   // stop at the first non-digit after the run
            }
        }
        if (digits.length() == 0) return -1;                            // no digits found at all
        try {
            return Integer.parseInt(digits.toString());                 // parse the accumulated digit run
        } catch (NumberFormatException e) {
            return -1;                                                   // digit run too large or otherwise unparseable
        }
    }

    /**
     * Reads an input stream fully as UTF-8 text.
     *
     * @param is Stream to read.
     * @returns The stream's full contents as a string.
     */
    private static String readAll(InputStream is) throws Exception { // reads an input stream fully to string
        StringBuilder sb = new StringBuilder();                        // accumulates the full response body
        try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) { // UTF-8 line reader over the stream
            String line;                                                 // current line being read
            while ((line = r.readLine()) != null) sb.append(line);      // append every line until EOF
        }
        return sb.toString();                                           // return the accumulated body
    }

    /**
     * Posts an update-available result to the main thread.
     *
     * @param cb    Callback to notify.
     * @param tag   Release tag name.
     * @param code  Release versionCode.
     * @param url   APK download URL.
     * @param notes Release notes/changelog body.
     * @returns void — invokes {@code cb.onUpdateAvailable} on the main thread.
     */
    private static void postAvailable(Callback cb, String tag, int code, String url, String notes) { // posts update-available result to main thread
        MAIN.post(() -> cb.onUpdateAvailable(tag, code, url, notes));   // hop to main thread and invoke the callback
    }

    /**
     * Posts an up-to-date result to the main thread.
     *
     * @param cb Callback to notify.
     * @returns void — invokes {@code cb.onUpToDate} on the main thread.
     */
    private static void postUpToDate(Callback cb) {                  // posts up-to-date result to main thread
        MAIN.post(cb::onUpToDate);                                      // hop to main thread and invoke the callback
    }

    /**
     * Posts an error result to the main thread.
     *
     * @param cb  Callback to notify.
     * @param msg Error message.
     * @returns void — invokes {@code cb.onError} on the main thread.
     */
    private static void postError(Callback cb, String msg) {        // posts error result to main thread
        MAIN.post(() -> cb.onError(msg));                               // hop to main thread and invoke the callback
    }
}

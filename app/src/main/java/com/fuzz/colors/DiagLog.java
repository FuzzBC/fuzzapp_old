package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.content.Context;                                       // resolves the app's own internal files dir

import java.io.File;                                                  // the log file itself
import java.io.FileWriter;                                            // append-mode writer
import java.io.IOException;                                           // thrown by file I/O, swallowed - best-effort only
import java.nio.file.Files;                                           // whole-file read/write for the trim path
import java.text.SimpleDateFormat;                                    // timestamp formatting
import java.util.Arrays;                                              // byte-array slicing for the trim path
import java.util.Date;                                                // current time for the timestamp
import java.util.Locale;                                              // fixed locale for the timestamp format

/**
 * File:        DiagLog.java
 * Description: Durable, append-only diagnostic trail for exactly the class
 *              of bug that's hard to catch live - a background MQTT/widget/
 *              battery-exemption event that only ever happens off-screen,
 *              with nobody watching Logcat at the moment it does (Logcat's
 *              own ring buffer rotates away within hours anyway - confirmed
 *              empty on a real repro attempt this session). Writes one line
 *              per event to the app's own internal storage
 *              (getFilesDir()/diag.log), readable after the fact via
 *              `adb shell run-as com.fuzz.colors cat files/diag.log` with
 *              no live ADB session needed at failure time - same idea as
 *              the LEDsTools HTA's Net.appendAutoLog(), Android side.
 *
 *              Best-effort throughout: a logging failure must never itself
 *              become a new way for the caller to break, same reasoning as
 *              every other best-effort log helper in this codebase (see
 *              DataSend's console fallbacks, LEDsTools' Net.debugLog()).
 * Author:      FuzzBC
 * Date:        2026-09-08
 */
final class DiagLog {                                                 // durable diagnostic log, static-only utility

    private static final String FILE_NAME = "diag.log";              // lives at getFilesDir()/diag.log
    private static final long   MAX_BYTES = 512 * 1024;               // trim once the file passes this size

    private DiagLog() { }                                             // static-only, never instantiated

    /**
     * Appends one timestamped line. Silently does nothing on any failure -
     * this must never throw or block the caller's own real work.
     *
     * @param ctx Context used to resolve the app's internal files dir.
     * @param tag Short source tag (e.g. "BATTERY", "MQTT-WIDGET").
     * @param msg The message to log.
     * @returns void — appends the line to disk as a side effect.
     */
    static void log(Context ctx, String tag, String msg) {           // appends one timestamped diagnostic line
        try {
            File f = new File(ctx.getApplicationContext().getFilesDir(), FILE_NAME); // the durable log file
            _trimIfHuge(f);                                            // keep the file from growing unbounded
            String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()); // millisecond-precision timestamp
            try (FileWriter w = new FileWriter(f, true)) {             // open in append mode
                w.write("[" + ts + "] [" + tag + "] " + msg + "\n");   // write the formatted line
            }
        } catch (Exception e) { /* best-effort only - must never break the caller */ } // swallow any failure
    }

    /**
     * Keeps the log from growing unbounded: once past MAX_BYTES, drops the
     * older half (rounded to the next line boundary so no line is split).
     *
     * @param f The log file to check/trim.
     * @returns void — rewrites the file as a side effect if it was oversized.
     */
    private static void _trimIfHuge(File f) {                        // trims the log file once it passes MAX_BYTES
        try {
            if (!f.exists() || f.length() <= MAX_BYTES) return;        // nothing to trim yet
            byte[] all = Files.readAllBytes(f.toPath());                // read the whole file
            int start = all.length - (int) (MAX_BYTES / 2);            // aim to keep the newest half
            if (start < 0) start = 0;                                   // guard against a negative index
            while (start < all.length && all[start] != '\n') start++;  // advance to the next full line boundary
            byte[] kept = Arrays.copyOfRange(all, Math.min(start + 1, all.length), all.length); // the newest portion, whole lines only
            Files.write(f.toPath(), kept);                              // rewrite the trimmed file
        } catch (IOException e) { /* best-effort only */ }             // swallow any failure
    }
}

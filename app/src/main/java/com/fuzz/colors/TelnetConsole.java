package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        TelnetConsole.java
 * Description: SmartTV + Diffuser telnet console clients. Owns the
 *              TelnetLayout bubble: two independent terminal panes,
 *              SmartTV on top, Diffuser on the bottom - each one only
 *              visible while ITS OWN telnet link is enabled (see
 *              MainActivity._UpdateTelnetPaneVisibility()), so a
 *              single-enabled pane fills the whole window and both
 *              together split it evenly. This restores what the layout's
 *              own long-standing comment already called for ("Split
 *              top/bottom: APP (SmartTV R4) over DIFFUSER") but was never
 *              actually built - only the Diffuser pane existed, even
 *              though the "TV TELNET" debug-grid toggle has always been
 *              able to arm the SmartTV's own telnet server
 *              (SET_TELNET_ENABLE) with nowhere in the app to actually
 *              view it.
 *
 *              Lifecycle (per pane, independent):
 *                1. Constructed once by Main._Init_Global() with each
 *                   pane's RecyclerView + status label.
 *                2. setDiffuserEnabled(true) / setSmartTvEnabled(true) -
 *                   arms that pane's client. Target IPs are the same
 *                   fixed addresses the rest of the app already uses
 *                   (DataSend.ARDUINO_IP for the SmartTV, the Diffuser's
 *                   own static IP).
 *                3. setXxxEnabled(false) - closes that pane's socket,
 *                   stops its thread. The other pane is unaffected either
 *                   way.
 *
 *              Reader thread (one per pane): connect -&gt; stream lines
 *              into pane -&gt; on drop, retry every RECONNECT_MS while
 *              still enabled.
 *
 *              References used here (short aliases): Main = MainActivity
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.util.Log;                                              // diagnostic logging throughout connect/read/retry
import android.widget.TextView;                                       // per-pane status chip

import androidx.recyclerview.widget.RecyclerView;                     // per-pane scrolling console list

import java.io.BufferedReader;                                        // line-buffered reader over the telnet socket
import java.io.FilterInputStream;                                     // base class for the ping-stripping stream wrapper
import java.io.IOException;                                           // thrown by socket I/O
import java.io.InputStream;                                           // raw socket input stream
import java.io.InputStreamReader;                                     // decodes the socket stream as UTF-8 text
import java.io.OutputStream;                                          // used to reply to liveness pings and send QUIT
import java.net.InetSocketAddress;                                    // target host:port for the telnet connection
import java.net.Socket;                                               // the telnet TCP socket itself
import java.nio.charset.StandardCharsets;                             // UTF-8/ASCII charsets used for encode/decode

public class TelnetConsole {                                          // owns both SmartTV and Diffuser telnet console panes

    private static final String TAG = "TELNET_CONSOLE";              // log tag for this class

    // --------------------------------------------------------
    // Constants
    // --------------------------------------------------------
    private static final int TELNET_PORT   = 23;                     // telnet port on both devices - matches firmware TELNET_PORT
    private static final int CONNECT_MS    = 3000;                   // socket connect timeout, ms
    private static final int RECONNECT_MS  = 3000;                   // delay between reconnect attempts while enabled, ms

    /**
     * Sent right before the socket is torn down so the device closes the
     * session on its own side. Both firmwares treat 'Q' as quit; the
     * trailing CRLF terminates the line for the diffuser's parser.
     */
    private static final String QUIT_CMD   = "Q\r\n";                 // quit command sent before a graceful close

    private static final int QUIT_GRACE_MS = 120;                     // grace period after QUIT_CMD before the hard close, ms

    /**
     * SmartTV-only liveness ping/pong (LIVENESS_PING_BYTE/LIVENESS_PONG_BYTE
     * in Globals.h) - the firmware's Telnet::Mirror() now stops sending
     * after LIVENESS_TIMEOUT_MS without a reply, since a WiFiClient
     * reporting "connected" doesn't reliably mean anyone's actually there
     * (see Telnet.cpp's own comment on WiFiS3's accept()/connected() quirks).
     * This pane replies automatically and transparently - see
     * PingReplyInputStream below - so a live SmartTV connection here never
     * looks idle to the firmware. The Diffuser's ESP8266 telnet has no such
     * protocol, so this only applies to the "SMARTTV" session.
     */
    private static final int PING_BYTE = 0x05;                       // liveness ping byte sent by the SmartTV firmware
    private static final int PONG_BYTE = 0x06;                       // liveness pong byte replied back to the firmware

    /**
     * Strips PING_BYTE out of the stream before it ever reaches the
     * UTF-8/line reader (so it never shows up as a stray glyph in the
     * console) and writes PONG_BYTE straight back on the same socket the
     * instant one is seen. Everything else passes through untouched.
     */
    private static final class PingReplyInputStream extends FilterInputStream { // transparently answers SmartTV liveness pings
        private final OutputStream out;                                // socket output stream used to reply with PONG_BYTE

        /**
         * Wraps a raw socket input stream with automatic ping-reply
         * behavior.
         *
         * @param in  The raw socket input stream to wrap.
         * @param out The socket output stream to write pong replies to.
         */
        PingReplyInputStream(InputStream in, OutputStream out) {      // wraps the raw stream, remembers the reply output
            super(in);                                                 // delegate reads to the wrapped stream by default
            this.out = out;                                            // store output stream for pong replies
        }

        /**
         * Writes a pong byte back on the same socket.
         *
         * @returns void — writes to {@code out}, swallowing any I/O failure.
         */
        private void replyPong() {                                    // writes pong byte back on ping
            try { out.write(PONG_BYTE); out.flush(); } catch (IOException ignored) { } // best-effort reply, socket may already be closing
        }

        /**
         * Reads a single byte, transparently answering and dropping any
         * ping bytes encountered first.
         *
         * @returns The next non-ping byte, or -1 at end of stream.
         */
        @Override public int read() throws IOException {              // single-byte read stripping ping bytes
            int b;                                                     // byte just read from the wrapped stream
            while ((b = super.read()) == PING_BYTE) replyPong();       // consume and reply to every ping byte transparently
            return b;                                                  // return the first non-ping byte (or -1 at EOF)
        }

        /**
         * Reads into a buffer, transparently answering and dropping any
         * ping bytes encountered, compacting the remaining bytes in place.
         *
         * @param b   Destination buffer.
         * @param off Offset into the buffer to start writing at.
         * @param len Maximum number of bytes to read.
         * @returns The number of non-ping bytes read, or -1/0 per InputStream contract.
         */
        @Override public int read(byte[] b, int off, int len) throws IOException { // bulk read stripping ping bytes
            while (true) {                                              // loop until real bytes are available or EOF
                int n = super.read(b, off, len);                        // read a raw chunk from the wrapped stream
                if (n <= 0) return n;                                   // EOF or nothing available, propagate as-is
                int w = 0;                                              // write cursor for compacted (non-ping) bytes
                for (int i = 0; i < n; i++) {                           // walk every byte just read
                    if ((b[off + i] & 0xFF) == PING_BYTE) { replyPong(); continue; } // reply to and drop ping bytes
                    b[off + w++] = b[off + i];                          // compact real bytes toward the start of the range
                }
                if (w > 0) return w;                                    // return however many real bytes survived
                // whole chunk was ping byte(s) - block for more instead of returning 0
            }
        }
    }

    /** Static diffuser IP address (its own DHCP reservation - unlike the
     * SmartTV, this one doesn't already have a shared constant elsewhere). */
    private static final String DIFFUSER_IP = "192.168.1.203";       // fixed diffuser telnet target address

    // --------------------------------------------------------
    // References
    // --------------------------------------------------------
    private final MainActivity Main;                                  // back-reference to Main for runOnUiThread + console lists

    private final Session smarttv;                                    // SmartTV pane's session state
    private final Session diffuser;                                   // Diffuser pane's session state

    // --------------------------------------------------------
    // Constructor
    // --------------------------------------------------------
    /**
     * Creates both telnet sessions, wiring each to its own pane views.
     *
     * @param main          The running MainActivity instance. Must not be null.
     * @param rvSmartTv     SmartTV pane RecyclerView.
     * @param statusSmartTv SmartTV pane status label.
     * @param rvDif         Diffuser pane RecyclerView.
     * @param statusDif     Diffuser pane status label.
     */
    public TelnetConsole(MainActivity main,
                          RecyclerView rvSmartTv, TextView statusSmartTv,
                          RecyclerView rvDif, TextView statusDif) {   // constructs both independent pane sessions
        this.Main = main;                                              // store back-reference to the hosting activity
        smarttv  = new Session("SMARTTV", DataSend.ARDUINO_IP, rvSmartTv, statusSmartTv); // SmartTV pane, target is the shared Arduino IP
        diffuser = new Session("DIFFUSER", DIFFUSER_IP, rvDif, statusDif); // Diffuser pane, target is its own static IP
    }

    // --------------------------------------------------------
    // Public API
    // --------------------------------------------------------
    /**
     * Reports whether the Diffuser telnet pane is switched on.
     *
     * @returns True while the Diffuser telnet pane is enabled.
     */
    public boolean isEnabled() {                                     // true while Diffuser pane is on
        return diffuser.enabled;                                       // read the Diffuser session's enabled flag
    }

    /**
     * Reports whether the SmartTV telnet pane is switched on.
     *
     * @returns True while the SmartTV telnet pane is enabled.
     */
    public boolean isSmartTvEnabled() {                               // true while SmartTV pane is on
        return smarttv.enabled;                                        // read the SmartTV session's enabled flag
    }

    /**
     * Master on/off for the Diffuser pane. See {@link Session#setEnabled}.
     *
     * @param on True to enable, false to disable.
     * @returns void — toggles the Diffuser session as a side effect.
     */
    public void setEnabled(boolean on) {                              // master on/off for Diffuser pane
        diffuser.setEnabled(on);                                       // delegate to the Diffuser session
    }

    /**
     * Master on/off for the SmartTV pane. See {@link Session#setEnabled}.
     *
     * @param on True to enable, false to disable.
     * @returns void — toggles the SmartTV session as a side effect.
     */
    public void setSmartTvEnabled(boolean on) {                      // master on/off for SmartTV pane
        smarttv.setEnabled(on);                                        // delegate to the SmartTV session
    }

    /**
     * Wipes the Diffuser terminal pane.
     *
     * @returns void — clears the Diffuser adapter's lines.
     */
    public void clear() {                                             // wipes Diffuser terminal pane
        diffuser.adapter.clear();                                      // clear the Diffuser pane's console adapter
    }

    /**
     * Wipes the SmartTV terminal pane.
     *
     * @returns void — clears the SmartTV adapter's lines.
     */
    public void clearSmartTv() {                                     // wipes SmartTV terminal pane
        smarttv.adapter.clear();                                       // clear the SmartTV pane's console adapter
    }

    // --------------------------------------------------------
    // Per-target connection state + reader loop
    // --------------------------------------------------------
    /**
     * One independent telnet client: its own socket, reader thread,
     * generation counter, and UI targets. Non-static inner class so it
     * can reach Main.runOnUiThread() directly, same as the single-pane
     * version this replaces.
     */
    private final class Session {                                    // one pane's independent telnet client state
        final String tag;                                             // "SMARTTV" or "DIFFUSER", used in logs and ping gating
        final String ip;                                               // this pane's fixed target IP address
        final RecyclerView   rv;                                       // this pane's scrolling console list
        final ConsoleAdapter adapter;                                  // this pane's console line adapter
        final TextView       status;                                   // this pane's status chip

        volatile boolean enabled = false;                             // master switch, set by Main from persisted prefs

        Thread thread;                                                 // reader thread + live socket (socket kept for hard close)
        Socket socket;                                                 // the live telnet socket, if connected

        /**
         * Connect generation. Bumped on every disable so a stale reader
         * thread that wakes from a blocking read knows to die instead of
         * touching the UI or reconnecting.
         */
        int generation;                                               // monotonically increasing connect-attempt generation counter

        /**
         * Creates one pane's session, binding it to its own views.
         *
         * @param tag    "SMARTTV" or "DIFFUSER", used in logs and ping gating.
         * @param ip     This pane's fixed target IP address.
         * @param rv     This pane's scrolling console list.
         * @param status This pane's status chip.
         */
        Session(String tag, String ip, RecyclerView rv, TextView status) { // stores config, wires up the console adapter
            this.tag = tag;                                             // remember this pane's identity tag
            this.ip = ip;                                               // remember this pane's target IP
            this.rv = rv;                                               // remember this pane's RecyclerView
            this.status = status;                                       // remember this pane's status chip
            adapter = new ConsoleAdapter(R.layout.item_telnet_line);    // build the console line adapter for this pane
            rv.setAdapter(adapter);                                     // bind adapter to the RecyclerView
            rv.setItemAnimator(null); // high-frequency log lines - skip animations
            setStatus("OFF", ThemeManager.getColor(Main, R.color.telnet_status_idle)); // initial status chip: off/idle
        }

        /**
         * Session-level on/off toggle. Starts or stops the connect/read
         * loop for this pane.
         *
         * @param on True to enable, false to disable.
         * @returns void — starts/stops the pane's reader thread as a side effect.
         */
        void setEnabled(boolean on) {                                 // session-level on/off toggle
            if (enabled == on) return;                                 // no-op if already in the requested state
            Log.d(TAG, tag + " setEnabled(" + on + ")");               // log the requested state change
            enabled = on;                                               // update the master switch

            if (on) {                                                   // turning this pane on
                setStatus("CONNECT…", ThemeManager.getColor(Main, R.color.telnet_status_connecting)); // show connecting status immediately
                startPane();                                             // spawn the connect/read/retry thread
            } else {                                                    // turning this pane off
                stopPane();                                              // invalidate the reader and close politely
                setStatus("OFF", ThemeManager.getColor(Main, R.color.telnet_status_idle)); // show off status
            }
        }

        /**
         * Spawns the connect/read/retry loop for this pane.
         *
         * @returns void — starts a background thread as a side effect.
         */
        void startPane() {                                            // spawns connect/read/retry loop thread
            final int myGen = ++generation;                             // this attempt's generation, bumped for staleness checks

            thread = new Thread(() -> {                                 // background reader/reconnect loop
                while (enabled && myGen == generation) {                // keep looping while still enabled and current
                    Socket s = new Socket();                             // fresh socket for this connect attempt
                    try {
                        Log.d(TAG, tag + " gen=" + myGen + " connecting to " + ip + ":" + TELNET_PORT); // log the connect attempt
                        postStatus(myGen, "CONNECT…", ThemeManager.getColor(Main, R.color.telnet_status_connecting)); // show connecting status
                        s.connect(new InetSocketAddress(ip, TELNET_PORT), CONNECT_MS); // attempt the TCP connection with timeout
                        socket = s;                                       // remember the live socket for hard close on stop
                        Log.d(TAG, tag + " gen=" + myGen + " connected"); // log successful connection
                        postStatus(myGen, ip, ThemeManager.getColor(Main, R.color.telnet_status_connected)); // show connected status (IP as label)

                        // Both firmwares print UTF-8 - decoding as Latin-1 mangles it.
                        InputStream rawIn = s.getInputStream();          // raw socket input stream
                        if ("SMARTTV".equals(tag)) rawIn = new PingReplyInputStream(rawIn, s.getOutputStream()); // wrap with ping-auto-reply only for SmartTV
                        BufferedReader in = new BufferedReader(new InputStreamReader(
                                rawIn, StandardCharsets.UTF_8));         // UTF-8 line reader over the (possibly wrapped) stream

                        String line;                                     // current line read from the socket
                        while (enabled && myGen == generation
                                && (line = in.readLine()) != null) {    // keep reading while still enabled/current and lines remain
                            final String msg = sanitize(line);            // strip control bytes from the raw line
                            Log.v(TAG, tag + " gen=" + myGen + " rx: " + msg); // verbose log of the received line
                            Main.runOnUiThread(() -> {                    // hop to the UI thread to update the console
                                if (myGen != generation) return; // stale
                                appendLine(msg);                          // append the sanitized line to this pane
                            });
                        }
                        Log.d(TAG, tag + " gen=" + myGen + " stream ended (readLine returned null or disabled)"); // log stream end
                    } catch (Exception e) {
                        // connect refused / timeout / stream drop - fall to retry
                        Log.d(TAG, tag + " gen=" + myGen + " " + e.getClass().getSimpleName() + ": " + e.getMessage()); // log the failure reason
                    } finally {
                        try { s.close(); } catch (Exception ignored) { } // always close this attempt's socket
                        if (socket == s) socket = null;                  // clear the live-socket reference if it's still this one
                    }

                    if (!enabled || myGen != generation) break;          // stop looping if disabled or superseded
                    Log.d(TAG, tag + " gen=" + myGen + " retrying in " + RECONNECT_MS + "ms"); // log the upcoming retry
                    postStatus(myGen, "RETRY…", ThemeManager.getColor(Main, R.color.telnet_status_error)); // show retry status
                    try { Thread.sleep(RECONNECT_MS); } catch (InterruptedException e) { break; } // wait before retrying, or exit if interrupted
                }
            }, "Telnet-" + tag);                                          // name the thread for easier debugging
            thread.start();                                              // launch the reader/reconnect thread
        }

        /**
         * Invalidates the reader and closes the session politely: a 'Q'
         * quit byte is written first so the firmware drops the client
         * itself (see closeAsync()), instead of leaving a half-open slot
         * behind until its next connected() poll.
         *
         * @returns void — closes the socket and stops the thread as a side effect.
         */
        void stopPane() {                                              // invalidates reader and closes session politely
            generation++;                                                // bump generation so any in-flight reader treats itself as stale
            Socket s = socket;                                            // snapshot the current live socket
            socket = null;                                                // clear the live-socket reference immediately
            if (s != null) closeAsync(s);                                // off-thread graceful close, if a socket was live
            if (thread != null) {                                         // a reader thread was running
                thread.interrupt();                                       // interrupt it (in case it's sleeping in a retry wait)
                thread = null;                                            // clear the thread reference
            }
        }

        /**
         * Off-thread graceful close: write QUIT_CMD, give the device a
         * moment to act on it, then hard-close. Never runs on the UI
         * thread - socket I/O there throws NetworkOnMainThreadException,
         * and setEnabled(false) is called straight from a click listener.
         *
         * The socket is closed no matter what: if the write fails (link
         * already dropped) the finally block still tears it down, which
         * also unblocks the reader thread's pending readLine().
         *
         * @param s Socket to shut down. May already be closed.
         * @returns void — closes {@code s} as a side effect, off the UI thread.
         */
        void closeAsync(final Socket s) {                              // off-thread QUIT-then-close of socket
            new Thread(() -> {                                            // dedicated close thread, never touches the UI thread
                try {
                    s.getOutputStream().write(QUIT_CMD.getBytes(StandardCharsets.US_ASCII)); // send the quit command
                    s.getOutputStream().flush();                          // ensure it's actually sent
                    Thread.sleep(QUIT_GRACE_MS); // let the firmware run its own stop()
                } catch (Exception ignored) {
                    // link already gone - the close below is all that's left
                } finally {
                    try { s.close(); } catch (Exception ignored) { }     // always hard-close, regardless of quit outcome
                }
            }, "Telnet-" + tag + "-close").start();                      // name and launch the close thread
        }

        /**
         * UI-thread append plus bottom autoscroll for this pane.
         *
         * @param msg The sanitized line to append.
         * @returns void — updates the adapter and RecyclerView as a side effect.
         */
        void appendLine(String msg) {                                   // UI-thread append plus autoscroll
            if (adapter.appendLine(msg)) {                                // append, true if the oldest line was dropped (MAX_LINES cap)
                adapter.notifyItemRemoved(0); // dropped oldest line (MAX_LINES cap)
            }
            int lastPos = adapter.getItemCount() - 1;                    // index of the newly appended line
            adapter.notifyItemInserted(lastPos);                          // notify the RecyclerView of the new item
            rv.scrollToPosition(lastPos);                                 // scroll to reveal the newest line
        }

        /**
         * Posts a status chip update from a worker thread
         * (generation-guarded).
         *
         * @param myGen The calling attempt's generation, checked against current.
         * @param text  Status chip text.
         * @param color Status chip text color.
         * @returns void — updates the status chip on the UI thread if still current.
         */
        void postStatus(final int myGen, final String text, final int color) { // posts status chip update from worker thread
            Main.runOnUiThread(() -> {                                    // hop to the UI thread
                if (myGen != generation) return; // stale
                setStatus(text, color);                                    // apply the status chip update
            });
        }

        /**
         * UI-thread status chip setter.
         *
         * @param text  Status chip text.
         * @param color Status chip text color.
         * @returns void — updates {@code status} directly.
         */
        void setStatus(String text, int color) {                       // UI-thread status chip setter
            if (status == null) return;                                  // no status view bound, nothing to do
            status.setText(text);                                         // set status chip text
            status.setTextColor(color);                                   // set status chip text color
        }
    }

    /**
     * Drops CR and every other control byte (telnet IAC negotiation, NUL
     * padding, stray escapes) so a malformed line can't inject boxes or
     * blank glyphs into the terminal. Tabs are kept for column alignment.
     *
     * @param line One raw line straight off the socket.
     * @returns Printable-only line.
     */
    private static String sanitize(String line) {                    // strips control bytes from a raw line
        StringBuilder out = new StringBuilder(line.length());          // accumulates the sanitized characters
        for (int i = 0; i < line.length(); i++) {                      // walk every character of the raw line
            char c = line.charAt(i);                                    // this character
            if (c == '\t' || c >= 0x20) out.append(c);                  // keep tabs and printable characters, drop everything else
        }
        return out.toString();                                          // return the sanitized line
    }
}

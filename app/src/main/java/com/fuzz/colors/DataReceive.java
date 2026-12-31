package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        DataReceive.java
 * Description: Alias: DATAr. Shared inbound layer for the Arduino
 *              controller - NOT UDP-only. Parses every binary v1 frame
 *              and dispatches to the correct handler (LED update, STS
 *              update, etc.) regardless of which transport delivered it:
 *              the local UDP receive loop below feeds _parseFrame()
 *              directly, while MqttTransport's cloud callback feeds the
 *              same parser via onCloudMessage(). Also:
 *              • Opens and owns the shared DatagramSocket (local UDP only).
 *              • Runs the background thread that listens for incoming
 *                local UDP packets from the Arduino.
 *              • Monitors connection health per transport -
 *                isUdpAvailable() for local UDP, isMqttArduinoAlive() for
 *                the cloud link - and drives the status label (see
 *                _setStatus()/Status).
 *
 *              PROTOCOL ADAPTATION (from the original ASCII scheme):
 *              Every packet is now a binary v1 frame (MAGIC/FLAGS/SEQ/
 *              OPCODE/payload/CRC8, see com.fuzz.colors.protocol.Frame /
 *              01_PROTOCOL.md), not an ASCII string starting with a
 *              marker char. There is no more ASCII-vs-binary branch in
 *              the receive loop (the old 'LK' compressed colour packet
 *              needed one; TELEM_COLOR_SYNC uses the exact same
 *              FILL/SETN record encoding that packet did, so
 *              _recvColorSync() below is nearly a line-for-line port of
 *              the old _recvLedColorBin()). ACK vs telemetry is
 *              classified by the frame's own FLAGS bits (IS_ACK first,
 *              else dispatch by OPCODE), not by a leading '#'/'*' marker
 *              character.
 *
 *              How to use:
 *                1.  Instantiate once in Main (MainActivity):
 *                        DATAr = new DataReceive(this, LED, SET, STS);
 *
 *                2.  After construction, share the open socket with DATAs:
 *                        DATAs.setSocket(DATAr.getSocket());
 *
 *                3.  Lifecycle calls from Main:
 *                        DATAr.init()         – open socket (called in onCreate)
 *                        DATAr.setup()        – send welcome, start receive loop
 *                        DATAr.startReceiving() – call in onResume
 *                        DATAr.stopReceiving()  – call in onPause / onDestroy
 *                        DATAr.reconnect()    – re-open socket after failure
 *                        DATAr.isUdpAvailable()      – check local UDP liveness
 *                        DATAr.isMqttArduinoAlive()  – check cloud (MQTT) liveness
 *
 *              References used here (short aliases):
 *                Main  = MainActivity
 *                DATAs  = DataSend
 *                DATAr  = DataReceive   (this class)
 *                LED   = LEDManager
 *                SET   = SettingsManager
 *                STS   = StatusManager
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.os.Handler;                                            // marshals timeout checks + UI dispatch onto the main looper
import android.os.Looper;                                             // main looper reference for the Handler
import android.util.Log;                                              // diagnostic logging throughout every receive path

import java.io.IOException;                                           // generic socket I/O failure
import java.net.DatagramPacket;                                       // incoming UDP packets
import java.net.DatagramSocket;                                       // the shared UDP socket, owned by this class
import java.net.SocketException;                                      // thrown by socket setup failures
import java.net.SocketTimeoutException;                               // expected/normal receive-loop timeout

import com.fuzz.colors.protocol.Frame;                                // binary v1 frame parser
import com.fuzz.colors.protocol.ProtocolOpcodes;                      // opcode constants and payload pack/unpack

public class DataReceive {                                            // shared inbound layer for the Arduino controller

    // --------------------------------------------------------
    // Constants – must match the Arduino firmware
    // --------------------------------------------------------
    // Arduino IP/port live in ONE place only: DataSend.ARDUINO_IP /
    // DataSend.ARDUINO_PORT. Referenced below (socket bind + status display) so
    // the address is changed from a single side. Do NOT redeclare here.

    /**
     * How often the connection watchdog re-checks (ms). Kept short so a real
     * drop is noticed promptly; this is the poll cadence, not the loss threshold.
     */
    public static final int UDP_TIMEOUT = 2000;                       // watchdog poll cadence, ms

    /**
     * Silence (ms) after which the link is declared lost. Must exceed the
     * firmware keep-alive interval with margin, or the app would flap to
     * "CONNECTION LOST" during every idle gap between pings.
     */
    public static final int CONN_LOST_TIMEOUT = 25000;                // silence threshold before declaring the link lost, ms

    /**
     * First-contact grace (ms): after a UDP welcome/probe is sent, the local
     * link is treated as "available" this long even before any reply, so a
     * fresh connect isn't demoted to cloud instantly. Past this with no UDP
     * packet, isUdpAvailable() returns false and the transport supervisor falls
     * over to cloud. Should match Main.UDP_FALLBACK_MS.
     */
    public static final int UDP_PROBE_GRACE = 4000;                   // first-contact grace window after a probe, ms

    // --------------------------------------------------------
    // Connection status enum  (used by Main to update UI)
    // --------------------------------------------------------
    public enum Status { NoWifi, Connected, Cloud, CloudNoReply, ConnectionLost, NoConnection } // every UI-facing connection state

    // --------------------------------------------------------
    // State
    // --------------------------------------------------------
    /** Shared socket – created here, injected into DATAs */
    private DatagramSocket socket;                                    // shared UDP socket, owned by this class

    /** Background receive thread */
    private Thread receiveThread;                                     // background receive-loop thread

    /** Flag that keeps the while-loop alive */
    private boolean isReceiving = false;                              // true while the receive loop should keep running

    /**
     * Static mirror of "the app's own receive thread is actively consuming
     * DataSend.ARDUINO_PORT right now" - true only between startReceiving()
     * and stopReceiving()/the socket-exception bailout, i.e. while the app is
     * foregrounded and genuinely listening for a reply. Exists so headless
     * callers with no MainActivity/DataReceive instance (WidgetStatusFetcher,
     * running from WidgetUpdateWorker) can tell whether binding their own
     * short-lived socket to the same port would race the live app for its
     * own replies. See isReceivingActively() / WidgetStatusFetcher._fetchLocalUdp().
     */
    private static volatile boolean sReceivingActively = false;       // true while the app's own receive loop owns the port

    /** Timestamp of the last successfully received packet (ms) */
    private long lastReceiveTime = 0;                                 // timestamp of the last successfully received packet

    /**
     * Timestamp of the last packet received specifically over the LOCAL UDP
     * socket (ms). Distinct from lastReceiveTime, which cloud traffic also
     * refreshes — using that for isUdpAvailable() would let cloud packets spoof
     * local liveness and flap the transport. Written on the receive thread,
     * read from sender threads, hence volatile.
     */
    private volatile long lastUdpRxTime = 0;                          // timestamp of the last packet received specifically over local UDP

    /**
     * Timestamp of the last genuine (non-echo) payload received over the
     * MQTT cloud link (ms). Mirrors lastUdpRxTime for the cloud transport:
     * a live broker SESSION (MqttTransport.isConnected()) only proves the
     * phone reached HiveMQ, not that the board is listening on the other
     * end, so this is the only real proof the Arduino is reachable over
     * cloud. Written from MqttTransport's callback thread, read from the
     * UI/supervisor thread, hence volatile.
     */
    private volatile long lastMqttRxTime = 0;                         // timestamp of the last genuine payload received over MQTT

    /** Timestamp of the last UDP welcome/probe sent, arming the first-contact grace. */
    private volatile long udpProbeAt = 0;                             // timestamp of the last UDP welcome/probe sent

    /** Current connection state (kept to avoid redundant UI updates) */
    private Status currentStatus = Status.NoWifi;                     // current connection status, avoids redundant UI churn

    // --------------------------------------------------------
    // Main-thread handler for timeout checks
    // --------------------------------------------------------
    private final Handler handler = new Handler(Looper.getMainLooper()); // main-thread handler for the timeout watchdog

    /**
     * Periodic runnable: checks whether the last received packet is
     * older than UDP_TIMEOUT and updates the connection status UI.
     * Reschedules itself automatically.
     */
    private final Runnable timeoutRunnable = new Runnable() {         // self-rescheduling connection-loss watchdog
        @Override
        public void run() {                                            // runs one watchdog tick
            long now = System.currentTimeMillis();                     // current timestamp
            if (lastReceiveTime > 0 && (now - lastReceiveTime) > CONN_LOST_TIMEOUT) { // no packet in too long
                _setStatus(Status.ConnectionLost);                      // declare the link lost
                lastReceiveTime = 0;   // reset so we don't spam
            }
            // Re-schedule
            handler.postDelayed(this, UDP_TIMEOUT);                    // schedule the next tick
        }
    };

    // --------------------------------------------------------
    // References
    // --------------------------------------------------------
    /**
     * Main – used to call:
     *   Main._Console()       log to debug console
     *   Main.runOnUiThread()  dispatch UI work from receive thread
     *   Main.TEXT_ConnectInfo  (updated via _setStatus)
     */
    private final MainActivity Main;                                  // back-reference to the hosting activity

    /**
     * LED – dispatches colour / brightness / selection updates.
     * Alias: LED (LEDManager)
     */
    private final LEDManager LED;                                     // LED state manager reference

    /**
     * SET – dispatches settings value updates.
     * Alias: SET (SettingsManager)
     */
    private final SettingsManager SET;                                // settings manager reference

    /**
     * STS – dispatches status / sensor data updates.
     * Alias: STS (StatusManager)
     */
    private final StatusManager STS;                                  // status manager reference

    /**
     * DATAs – the sender, used to resolve command ACKs.
     * Wired in from Main via setSender() after both are constructed.
     * Alias: DATAs (DataSend)
     */
    private DataSend DATAs;                                           // sender reference, for resolving ACKs

    // --------------------------------------------------------
    // Constructor
    // --------------------------------------------------------
    /**
     * Creates the receiver, wired to the subsystems it dispatches to.
     *
     * @param main  Running MainActivity (alias: Main). Must not be null.
     * @param led   LEDManager instance  (alias: LED).
     * @param set   SettingsManager instance (alias: SET).
     * @param sts   StatusManager instance   (alias: STS).
     */
    public DataReceive(MainActivity main,
                      LEDManager led,
                      SettingsManager set,
                      StatusManager sts) {                             // stores the subsystem references this class dispatches to
        this.Main = main;                                               // store the activity back-reference
        this.LED  = led;                                                // store the LED manager reference
        this.SET  = set;                                                // store the settings manager reference
        this.STS  = sts;                                                // store the status manager reference
    }

    /**
     * Wire the sender so incoming ACK frames can resolve pending commands.
     * Call once from Main after both DATAr and DATAs are constructed.
     *
     * @param udps  The DataSend instance (alias: DATAs).
     *
     * Called by: MainActivity (onCreate, once, after both DATAr and DATAs
     * are constructed).
     * @returns void — stores the sender reference.
     */
    public void setSender(DataSend udps) {                            // wires the sender so ACK frames can resolve pending commands
        this.DATAs = udps;                                              // store the sender reference
    }

    // ========================================================
    //  Socket lifecycle
    // ========================================================

    /**
     * Open the DatagramSocket and start the timeout checker.
     * Call once from Main.onCreate().
     * On failure, status is set to NoConnection.
     *
     * Called by: MainActivity (onCreate) and internally by reconnect().
     * @returns void — opens the socket and starts the watchdog as a side effect.
     */
    public void init() {                                              // opens the UDP socket and starts the timeout watchdog
        try {
            socket = new DatagramSocket(DataSend.ARDUINO_PORT);        // bind to the shared Arduino port
            socket.setReuseAddress(true);                               // allow quick rebind after close
            socket.setSoTimeout(200);   // short timeout for the receive loop

            Log.v("DATA_R", "Socket initialized on port " + DataSend.ARDUINO_PORT); // log the successful bind
            _setStatus(Status.Connected);                               // optimistically report connected
        } catch (Exception e) {                                         // bind failed (port in use, permission, etc.)
            e.printStackTrace();                                        // print the stack trace for debugging
            Log.v("DATA_R", "Socket init failed: " + e.getMessage());  // log the failure
            _setStatus(Status.NoConnection);                            // report no connection
        }

        // Start periodic timeout checker
        handler.postDelayed(timeoutRunnable, UDP_TIMEOUT);              // arm the connection-loss watchdog
    }

    /**
     * Post-init setup: clear console, start receive loop, send welcome.
     * Call once from Main.onCreate() AFTER init().
     *
     * Called by: MainActivity (onCreate).
     * @returns void — clears the console and starts the receive loop as a side effect.
     */
    public void setup() {                                             // post-init setup: clears console, starts the receive loop
        Log.v("DATA_R", "Setup called - clearing console and starting receive"); // log the setup call
        Main._Console_Clear();                                          // clear any stale console lines
        startReceiving();                                               // start the background receive loop
        // DATAs.sendWelcome() is called from Main after setup() returns
    }

    /**
     * Close and re-open the socket (e.g. after a WiFi drop).
     * Call from Main.onResume() or on detected socket failure.
     *
     * Called by: MainActivity._connectTransport() (onResume / manual retry
     * long-press), when on WiFi and the socket isn't already open.
     * @returns void — closes and re-opens the socket as a side effect.
     */
    public void reconnect() {                                         // closes and re-opens the socket after a failure
        Log.v("DATA_R", "Reconnect requested - closing and reopening socket"); // log the reconnect attempt
        if (socket != null) socket.close();                            // close the old socket first
        init();                                                          // reopen a fresh socket
    }

    /**
     * Close the socket and stop the timeout handler.
     * Call from Main.onDestroy().
     *
     * Called by: MainActivity (onDestroy).
     * @returns void — releases the socket and watchdog as a side effect.
     */
    public void destroy() {                                           // releases the socket and watchdog permanently
        Log.v("DATA_R", "Destroy called - stopping receive and closing socket"); // log the destroy call
        stopReceiving();                                                // stop the receive loop
        handler.removeCallbacks(timeoutRunnable);                      // cancel the watchdog
        if (socket != null && !socket.isClosed()) {                    // socket still open
            socket.close();                                             // close it
        }
    }

    /**
     * Local UDP link usable for the ACTIVE transport decision.
     *
     * True only when WiFi + socket are up AND the board is actually answering
     * over UDP — either a real packet within CONN_LOST_TIMEOUT (proven live) or
     * still inside the first-contact grace after a welcome/probe. A wrong/offline
     * IP produces silence, not a socket error, so without this liveness gate the
     * app would sit on a dead UDP link forever; here it goes false past the
     * grace/timeout and the supervisor falls over to cloud automatically.
     *
     * Called by: MainActivity (Main._UDP_Available() wrapper - used
     * throughout the transport-selection/status logic and by DataSend to
     * pick UDP vs MQTT) and internally by _confirmLive().
     *
     * @returns true if the local UDP link is proven (or freshly probed) live.
     */
    public boolean isUdpAvailable() {                                 // reports whether local UDP is proven/probed live
        if (!Main._IsWifiConn())              return false;            // no WiFi at all - can't be local
        if (socket == null || socket.isClosed()) return false;         // socket not open
        long now = System.currentTimeMillis();                         // current timestamp
        if (lastUdpRxTime > 0 && now - lastUdpRxTime <= CONN_LOST_TIMEOUT) return true; // proven live
        if (udpProbeAt   > 0 && now - udpProbeAt   <= UDP_PROBE_GRACE)    return true;  // first-contact grace
        return false;                                                   // neither proven nor within grace
    }

    /**
     * Reports whether the socket is bound and open, regardless of liveness.
     *
     * Called by: MainActivity._superviseTransport() (guards the LAN probe
     * while parked on cloud).
     * @returns true if the socket is bound and open (regardless of liveness).
     */
    public boolean isSocketOpen() {                                   // reports whether the socket is bound and open
        return socket != null && !socket.isClosed();                    // true only if constructed and not closed
    }

    /**
     * Arm the first-contact grace — call right after sending a UDP welcome/probe.
     * Called by: MainActivity._connectTransport().
     * @returns void — arms the first-contact grace window as a side effect.
     */
    public void markUdpProbe() {                                     // arms the first-contact grace window
        udpProbeAt = System.currentTimeMillis();                       // record the probe timestamp
    }

    /**
     * Cloud (MQTT) link proven live: the Arduino has actually sent something
     * over the broker within CONN_LOST_TIMEOUT. A live MqttTransport
     * session only means the phone reached HiveMQ - it says nothing about
     * whether the board is on the other end, so this (not
     * MqttTransport.isConnected()) is what should gate the "CLOUD MODE"
     * label. See onCloudMessage(), the only writer.
     *
     * Called by: MainActivity (_refreshTransportStatus(), every supervisor
     * tick) and internally by _confirmLive().
     *
     * @returns true if the board has replied over cloud recently.
     */
    public boolean isMqttArduinoAlive() {                             // reports whether the board has replied over cloud recently
        long now = System.currentTimeMillis();                         // current timestamp
        return lastMqttRxTime > 0 && now - lastMqttRxTime <= CONN_LOST_TIMEOUT; // true only within the loss window
    }

    /**
     * Returns the shared DatagramSocket, for injecting into DATAs after init.
     *
     * Called by: MainActivity, to pass the socket to DataSend.setSocket().
     * @returns The shared DatagramSocket (inject into DATAs after init).
     */
    public DatagramSocket getSocket() {                               // returns the shared UDP socket for injection into DataSend
        return socket;                                                  // the shared socket instance
    }

    // ========================================================
    //  Receive loop
    // ========================================================

    /**
     * Start the background receive thread.
     * Safe to call multiple times – returns immediately if already running.
     *
     * Called by: setup() (initial start) and MainActivity._connectTransport()
     * (onResume / manual retry, when on WiFi).
     * @returns void — starts the background receive thread as a side effect.
     */
    public void startReceiving() {                                   // starts the background UDP receive thread
        if (receiveThread != null && receiveThread.isAlive()) {        // already running
            Log.v("DATA_R", "Receive thread already running");         // log the no-op
            return;                                                     // nothing to do
        }

        Log.v("DATA_R", "Starting receive thread");                    // log the start
        isReceiving = true;                                             // arm the loop-continuation flag
        sReceivingActively = true;                                      // mark the port as actively owned by this app
        receiveThread = new Thread(() -> {                              // build the receive-loop thread body
            byte[]         buffer = new byte[1024];                      // reusable receive buffer
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length); // reusable packet wrapper

            // Set socket timeout for the loop
            try {
                socket.setSoTimeout(100);                                 // short timeout so the loop can check isReceiving often
                Log.v("DATA_R", "Socket timeout set to 100ms");          // log the timeout setup
            } catch (SocketException e) {                                // socket unusable
                e.printStackTrace();                                     // print the stack trace for debugging
                isReceiving = false;                                     // stop the loop
                sReceivingActively = false;                              // release the "actively receiving" flag
                Log.i("DATA_ERR", "SOCKET EXCEPTION");                  // log the failure
                Log.v("DATA_R", "Socket exception: " + e.getMessage()); // verbose log detail
                Main.runOnUiThread(() ->
                    Main._Console(true, "--", "{#R}SOCKET EXCEPTION{##}")); // surface the failure to the console
                return;                                                  // bail out of the thread body entirely
            }

            while (isReceiving) {                                       // main receive loop
                try {
                    socket.receive(packet);                              // block up to 100ms waiting for a packet
                    final int len = packet.getLength();                  // captured length of the received datagram
                    Log.v("DATA_R", "UDP : Packet received, length: " + len); // log the receive
                    // Any datagram on our socket is the board answering locally,
                    // so this is the authoritative local-liveness signal that
                    // isUdpAvailable() gates on (cloud traffic must not touch it).
                    lastUdpRxTime = System.currentTimeMillis();          // stamp local-UDP liveness
                    // Every packet is a binary v1 frame now - no more ASCII vs
                    // raw-binary branch, just copy the reused socket buffer and
                    // hand it to the frame parser.
                    final byte[] data = java.util.Arrays.copyOf(packet.getData(), len); // copy out of the reused buffer before it's overwritten
                    Main.runOnUiThread(() -> {                           // marshal parsing onto the UI thread
                        lastReceiveTime = System.currentTimeMillis();     // stamp general liveness (any transport)
                        _parseFrame(data, len);                           // parse and dispatch the frame
                    });

                } catch (SocketTimeoutException e) {                    // no packet arrived within the timeout - normal
                    // Normal – just means no packet arrived within 100 ms
                    if (!isReceiving) break;                              // exit promptly if told to stop

                } catch (IOException e) {                                // some other socket I/O failure
                    if (!isReceiving) break;                              // exit promptly if told to stop
                    e.printStackTrace();                                  // print the stack trace for debugging
                }
            }
        });
        receiveThread.start();                                          // start the receive-loop thread
    }

    /**
     * Stop the background receive thread AND close the socket, freeing
     * ARDUINO_PORT while backgrounded.
     * Call from Main.onPause() and Main.onDestroy().
     *
     * Previously this only stopped the thread and left the socket bound
     * indefinitely - since onResume() already re-opens it via
     * isSocketOpen()/reconnect() (see MainActivity._connectTransport()),
     * that binding served no purpose while paused except to squat on the
     * port. A backgrounded app's dangling socket could silently steal
     * the widget's own WidgetStatusFetcher UDP replies instead of letting
     * them reach the widget's fresh socket bind - see WidgetStatusFetcher's
     * own port-collision comment, same race in the other direction.
     *
     * Called by: MainActivity (onPause) and internally by destroy().
     * @returns void — stops the receive thread and closes the socket as a side effect.
     */
    public void stopReceiving() {                                    // stops the receive thread and closes the socket
        Log.v("DATA_R", "Stop receiving called");                      // log the stop request
        if (receiveThread != null && receiveThread.isAlive()) {        // thread is currently running
            receiveThread.interrupt();                                  // request it to stop
        }
        isReceiving = false;                                            // clear the loop-continuation flag
        sReceivingActively = false;                                     // release the "actively receiving" flag
        if (socket != null && !socket.isClosed()) {                    // socket still open
            socket.close();                                             // close it, freeing the port
        }
    }

    /**
     * Reports whether the app's own receive thread is actively consuming
     * DataSend.ARDUINO_PORT right now (foregrounded, between startReceiving()
     * and stopReceiving()). NOT the same as isUdpAvailable() - this says
     * nothing about whether the board is answering, only whether something
     * else binding the same local port right now would steal the app's own
     * replies out from under it.
     *
     * Called by: WidgetStatusFetcher._fetchLocalUdp(), to skip its own bind
     * while the live app would collide with it (see class doc there).
     *
     * @returns true if the app's own receive thread is actively consuming the port.
     */
    public static boolean isReceivingActively() {                    // reports whether the app's own loop currently owns the port
        return sReceivingActively;                                      // current cached state
    }

    // ========================================================
    //  Frame parser  (runs on UI thread via runOnUiThread)
    // ========================================================

    /**
     * Feed a frame that arrived over the MQTT cloud link into the SAME
     * parser used for UDP. The wire format is byte-identical, so every
     * _recv* handler and the ACK path work unchanged. Marshalled onto the
     * UI thread to match the UDP receive loop.
     *
     * @param data  Raw frame bytes from the broker.
     * @param len   Byte length.
     *
     * Called by: MqttTransport.messageArrived() (cloud RX).
     * @returns void — parses and dispatches the cloud frame as a side effect.
     */
    public void onCloudMessage(final byte[] data, final int len) {   // feeds a cloud-arrived frame into the shared parser
        if (data == null || len == 0) return;                          // nothing to parse
        Log.v("DATA_R", "MQTT : frame received, length: " + len);      // log the cloud receive
        // Proof the Arduino itself is on the other end of the broker -
        // stamp this even if local ends up muting the payload below, so
        // isMqttArduinoAlive() stays accurate regardless of which
        // transport is currently primary.
        lastMqttRxTime = System.currentTimeMillis();                    // stamp cloud liveness unconditionally
        // Local UDP is the primary link only while it's actually usable.
        // _UDP_Available() (unlike raw _IsWifiConn()) already respects the
        // CLOUD ONLY pin, so a forced-cloud session still applies cloud
        // messages even with WiFi physically connected -- only a genuinely
        // active local link (AUTO/LOCAL ONLY with WiFi + socket up) mutes it.
        if (Main._UDP_Available()) return;                              // local is primary right now - ignore this cloud copy
        Main.runOnUiThread(() -> {                                      // marshal parsing onto the UI thread
            lastReceiveTime = System.currentTimeMillis();                // stamp general liveness (any transport)
            _parseFrame(data, len);                                      // parse and dispatch the frame
        });
    }

    /**
     * Route an incoming binary v1 frame to the correct handler.
     *
     * Called by: internal only - the local receive loop in startReceiving()
     * and onCloudMessage().
     *
     * @param data Raw frame bytes.
     * @param len  Byte length.
     * @returns void — dispatches the frame to its handler as a side effect.
     */
    private void _parseFrame(byte[] data, int len) {                 // routes an incoming binary frame to its handler
        Frame.Parsed f = Frame.parse(data, len);                       // parse the raw bytes into a structured frame
        if (!f.ok) {                                                    // parse failed (bad magic, CRC, length, etc.)
            Log.i("DATA_R", "MALFORMED FRAME [" + f.reason + "] len [" + len + "]"); // log the failure reason
            Main._Console(true, "◄◄", "MALFORMED FRAME [{#R}" + f.reason + "{##}]"); // surface it to the console
            return;                                                     // nothing more to do with a bad frame
        }

        boolean recognized = true;                                     // assume recognized unless the dispatch falls through

        if ((f.flags & ProtocolOpcodes.Flag.IS_ACK) != 0) {            // this frame is an ACK, not telemetry
            _recvAck(f.seq, f.payload);                                  // resolve the pending command
            _confirmLive();                                             // any ACK proves the current transport is live
            return;                                                     // ACKs don't fall through to the opcode dispatch below
        }

        byte opcode = (byte) f.opcode;                                  // this frame's telemetry opcode
        if (opcode == ProtocolOpcodes.Opcode.LOG) {                    // console log line
            _recvLog(f.seq, f.payload);                                  // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_COLOR_SYNC) { // LED color delta
            _recvColorSync(f.payload);                                   // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_DUAL_COLOR) { // dual-color sync
            _recvDualColor(f.payload);                                   // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_MAX_BRIGHTNESS) { // brightness ceiling
            _recvMaxBrightness(f.payload);                               // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_ENABLE) {    // LED strip enable/disable
            _recvEnable(f.payload);                                      // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_SETTINGS_FULL) { // full settings dump
            _recvSettingsFull(f.payload);                                // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_SETTINGS_ONE) { // one setting value
            _recvSettingsOne(f.payload);                                 // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_SAVE_RESULT) { // EEPROM save result
            _recvSaved(f.payload);                                       // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_DEVICE_ID) { // MQTT device id
            _recvDeviceId(f.payload);                                   // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_STATUS) {    // core system status
            _recvStatus(f.payload);                                     // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_CLIMATE) {   // temp/humidity
            _recvClimate(f.payload);                                    // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_LUX) {       // classified lux level
            _recvLux(f.payload);                                        // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_LINK) {      // WiFi/RSSI link quality
            _recvLink(f.payload);                                       // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_POWER) {     // supply voltage/current
            _recvPower(f.payload);                                      // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_FAULTS) {    // fault bitmask
            _recvFaults(f.payload);                                     // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_TEST_MODE) { // forced test mode
            _recvTestMode(f.payload);                                   // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_PARFUM_REMAINING) { // diffuser parfum minutes remaining
            _recvParfum(f.payload);                                     // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_DIFFUSER_USAGE) { // diffuser usage/refill stats
            _recvDiffuserUsage(f.payload);                               // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_DIFFUSER_STATUS) { // broader diffuser status push
            _recvDiffuserStatus(f.payload);                              // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_DIFFUSER_HISTORY) { // full refill-cycle history
            _recvDiffuserHistory(f.payload);                             // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.KEEPALIVE) {       // board's keep-alive ping
            _recvKeepAlive();                                           // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_DEBUG_FLAGS) { // runtime debug/verbose masks
            _recvDebugFlags(f.payload);                                 // handle it
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_POWER_TEST) { // 0.5 s supply reading for the graph
            if (f.payload.length >= ProtocolOpcodes.TelemPowerTestPayload.SIZE)
                Main.SupplyGraph.onSample(ProtocolOpcodes.TelemPowerTestPayload.unpack(f.payload, 0)); // ignored while it is closed
        } else if (opcode == ProtocolOpcodes.Opcode.TELEM_LIVE_MONITOR) { // DBG > REALTIME popup's live dashboard frame
            _recvLiveMonitor(f.payload);                                // handle it
        } else {                                                        // no handler matched this opcode
            recognized = false;                                         // mark as unrecognized
        }

        if (recognized) {                                               // a real handler ran
            _confirmLive();                                             // any recognized frame proves the current transport is live
        } else {                                                         // opcode fell through every branch above
            String opName = ProtocolOpcodes.opcodeName(opcode);         // human-readable opcode name
            Log.i("DATA_R", "OPCODE NOT HANDLED [" + opName + "]");    // log the unhandled opcode
            Main._Console(true, "◄◄",
                    "OPCODE NOT HANDLED [{#Y}" + opName + "{##}]");    // surface it to the console
        }
    }

    // ========================================================
    //  Individual receive handlers
    // ========================================================

    /**
     * ACK frame - resolves the pending command in DATAs so the app learns
     * whether that specific command was applied.
     *
     * @param seq      Sequence id from the frame header.
     * @param payload  ACK payload (result code).
     *
     * Called by: internal only - _parseFrame(). Feeds DataSend.ackResolve()
     * to resolve the pending command.
     * @returns void — resolves the pending command as a side effect.
     */
    private void _recvAck(int seq, byte[] payload) {                 // resolves a pending command from an incoming ACK frame
        if (payload.length < 1) {                                       // malformed/empty ACK payload
            Log.i("DATA_R", "ACK PAYLOAD EMPTY seq [" + seq + "]");    // log the malformed payload
            return;                                                     // nothing to resolve
        }
        ProtocolOpcodes.AckPayload ack = ProtocolOpcodes.AckPayload.unpack(payload, 0); // decode the result code
        Log.i("DATA_R", "ACK seq [" + seq + "] result [" + ack.result + "]"); // log the ACK
        if (DATAs != null) DATAs.ackResolve(seq, ack.result);          // resolve the pending command in DataSend
    }

    // ========================================================
    //  Device state pushed by the Arduino
    //  Held here so the UI can read it; every packet is also
    //  echoed to the Term console, where [values] chip up.
    // ========================================================

    /** Fault bits, mirroring the firmware's fault mask layout. */
    public static final int FAULT_WIFI = 0x0001, FAULT_NTP = 0x0002, FAULT_EEPROM = 0x0004,
                            FAULT_BME  = 0x0008, FAULT_DIF_NORESP = 0x0010, FAULT_DIF_NOWATER = 0x0020,
                            FAULT_EEPROM_BOOT = 0x0040, FAULT_MQTT = 0x0080;   // fault bitmask constants, mirroring the firmware

    /** Active test-mode value, 0 = none. */
    public int testMode = 0;                                          // currently forced test mode, 0 = none

    /** Link health. rssi is dBm (negative), 0 when down. */
    public int rssi = 0, wifiState = 0;                               // link quality state, updated by _recvLink()

    /** Latest fault bitmask. */
    public int faults = 0;                                            // current fault bitmask, updated by _recvFaults()

    /**
     * TELEM_TEST_MODE - the test mode currently forced, 0 = none.
     *
     * @param payload level(1) test mode value.
     * @returns void — applies the forced test mode as a side effect.
     */
    private void _recvTestMode(byte[] payload) {                     // applies the currently-forced test mode
        if (payload.length < 1) return;                                // malformed payload
        testMode = payload[0] & 0xFF;                                   // decode and store the test-mode value
        Log.v("DATA_R", "Test mode set to: " + testMode);              // verbose log of the new mode
        Main._Console(true, "◄◄", "TEST MODE ["
                + ((testMode == 0) ? "none" : SET_TestModeName(testMode)) + "]"); // surface it to the console
    }

    /**
     * Resolves a firmware test-mode name for a raw value.
     *
     * @param m Raw test-mode value.
     * @returns firmware test-mode name for a raw value. Called by: _recvTestMode() only.
     */
    private String SET_TestModeName(int m) {                         // resolves a firmware test-mode name for a raw value
        switch (m) {                                                    // map the raw value to its display name
            case 1:  return "TV ON";
            case 2:  return "TV OFF";
            case 3:  return "UDPRAW";
            case 4:  return "MOTION COM";
            case 5:  return "MOTION BED";
            case 6:  return "DIFFUSER";
            case 7:  return "LUX";
            default: return "UNKNOWN";                                  // unrecognized raw value
        }
    }

    /**
     * TELEM_CLIMATE - temperature + humidity.
     *
     * @param payload temp_c + humidity_pct fields.
     * @returns void — applies the climate reading as a side effect.
     */
    private void _recvClimate(byte[] payload) {                      // applies a temperature/humidity climate reading
        if (payload.length < 2) return;                                // malformed payload
        ProtocolOpcodes.TelemClimatePayload c = ProtocolOpcodes.TelemClimatePayload.unpack(payload, 0); // decode the payload
        Log.v("DATA_R", "Climate - temp: " + c.temp_c + " humidity: " + c.humidity_pct); // verbose log of the reading
        STS.applyClimate(c.temp_c, c.humidity_pct);                    // apply it to StatusManager
    }

    /**
     * TELEM_ENABLE - global LED enable (1) / disable (0).
     *
     * @param payload value field, non-zero = enabled.
     * @returns void — applies the enable state as a side effect.
     */
    private void _recvEnable(byte[] payload) {                       // applies the global LED enable/disable state
        if (payload.length < 1) return;                                // malformed payload
        ProtocolOpcodes.TelemEnablePayload e = ProtocolOpcodes.TelemEnablePayload.unpack(payload, 0); // decode the payload
        Log.v("DATA_R", "Enable state: " + (e.value != 0));            // verbose log of the state
        STS.applyEnable(e.value != 0);                                  // apply it to StatusManager
    }

    /**
     * TELEM_LINK - |rssi| dBm bucket + wifi state. The board buckets the
     * signal so this only arrives when the strength band or wifi state
     * actually changes. Feeds the top-left Arduino/WiFi indicator.
     *
     * @param payload rssi_bucket + wifi_state fields.
     * @returns void — applies the link-quality reading as a side effect.
     */
    private void _recvLink(byte[] payload) {                         // applies a WiFi/RSSI link-quality reading
        if (payload.length < 2) return;                                // malformed payload
        ProtocolOpcodes.TelemLinkPayload l = ProtocolOpcodes.TelemLinkPayload.unpack(payload, 0); // decode the payload
        rssi      = (l.rssi_bucket == 0) ? 0 : -l.rssi_bucket;         // convert the bucket to a negative dBm value
        wifiState = l.wifi_state;                                       // store the wifi state
        Log.v("DATA_R", "Link - rssi: " + rssi + " wifiState: " + wifiState); // verbose log of the reading
        Main.updateWifiSignal(l.rssi_bucket, wifiState);                // update the top-left status icon
        Log.i("DATA_R", "LINK rssi [" + rssi + "] wifi [" + wifiState + "]"); // log the reading
    }

    /**
     * TELEM_POWER - supply voltage + current from the board's INA219. Read
     * by the board every second, sent only when it changed. Not echoed to
     * the Term console, it would fill it.
     *
     * @param payload millivolts + milliamps + status fields.
     * @returns void — updates the supply pill in the TERM tab as a side effect.
     */
    private void _recvPower(byte[] payload) {                        // applies a supply voltage/current reading
        if (payload.length < ProtocolOpcodes.TelemPowerPayload.SIZE) return; // malformed payload
        ProtocolOpcodes.TelemPowerPayload p = ProtocolOpcodes.TelemPowerPayload.unpack(payload, 0); // decode the payload
        Log.v("DATA_R", "Power - mV: " + p.millivolts + " mA: " + p.milliamps + " status: " + p.status); // verbose log of the reading
        Main.updatePowerInfo(p.millivolts, p.milliamps, p.status);     // update the pill
    }

    /**
     * KEEPALIVE - ping from the board (every ~10 s). Reply in kind so it
     * knows the app is still here.
     *
     * Called by: _parseFrame() only. Calls DataSend.sendKeepAlive() in reply.
     * @returns void — replies with a keep-alive as a side effect.
     */
    private void _recvKeepAlive() {                                  // replies in kind to the board's keep-alive ping
        Log.v("DATA_R", "Keep-alive received, sending response");      // verbose log of the ping
        if (DATAs != null) DATAs.sendKeepAlive();                      // reply in kind
    }

    /**
     * TELEM_FAULTS - fault bitmask; only transitions are worth a console line.
     *
     * @param payload mask field, the full fault bitmask.
     * @returns void — applies the fault mask and logs transitions as a side effect.
     */
    private void _recvFaults(byte[] payload) {                       // applies the fault bitmask and logs any transitions
        if (payload.length < 2) return;                                // malformed payload
        ProtocolOpcodes.TelemFaultsPayload fp = ProtocolOpcodes.TelemFaultsPayload.unpack(payload, 0); // decode the payload
        int now = fp.mask;                                              // the fresh fault mask
        int raised  = now & ~faults;                                    // bits that just turned on
        int cleared = faults & ~now;                                    // bits that just turned off
        faults = now;                                                    // commit the new mask
        Log.v("DATA_R", "Faults - now: " + now + " raised: " + raised + " cleared: " + cleared); // verbose log of the transition

        if (raised  != 0) Main._Console(true, "◄◄", "{#R}FAULT{##} [" + _faultNames(raised) + "]"); // log newly-raised faults
        if (cleared != 0) Main._Console(true, "◄◄", "{#G}FAULT CLEARED{##} [" + _faultNames(cleared) + "]"); // log newly-cleared faults
        Main._NotifyStartupRelevantDataArrived();                       // let the startup-issues check react to fresh data
    }

    /**
     * Resolves comma-joined names for the set bits of a fault mask.
     *
     * @param mask Fault bitmask to decode.
     * @returns comma-joined names for the set bits of a fault mask. Called by: _recvFaults() only.
     */
    private String _faultNames(int mask) {                           // resolves human-readable names for a fault bitmask
        StringBuilder b = new StringBuilder();                          // accumulator for the matched names
        if ((mask & FAULT_WIFI)         != 0) b.append("WIFI ");       // WiFi instability
        if ((mask & FAULT_NTP)          != 0) b.append("NTP ");        // NTP sync failure
        if ((mask & FAULT_EEPROM)       != 0) b.append("EEPROM ");     // EEPROM write-verify failure
        if ((mask & FAULT_BME)          != 0) b.append("BME ");        // climate sensor failure
        if ((mask & FAULT_DIF_NORESP)   != 0) b.append("DIF-NORESP "); // diffuser not responding
        if ((mask & FAULT_DIF_NOWATER)  != 0) b.append("DIF-NOWATER "); // diffuser out of water
        if ((mask & FAULT_EEPROM_BOOT)  != 0) b.append("EEPROM-BOOT "); // EEPROM boot-check failure
        if ((mask & FAULT_MQTT)         != 0) b.append("MQTT ");       // MQTT unreachable
        return b.toString().trim();                                    // drop the trailing space
    }

    /**
     * TELEM_SAVE_RESULT - a scheduled EEPROM write finished.
     *
     * A command ack only means "accepted"; settings live in RAM until the
     * delayed write runs, so this is the first point at which a change is
     * safe across a power cut.
     *
     * @param payload result field, 0 = OK.
     * @returns void — logs the EEPROM save result as a side effect.
     */
    private void _recvSaved(byte[] payload) {                        // logs an EEPROM save-completed result
        if (payload.length < 1) return;                                // malformed payload
        int result = payload[0] & 0xFF;                                 // decode the result code
        Log.v("DATA_R", "EEPROM save result: " + result);              // verbose log of the result
        Main._Console(true, "◄◄", (result == 0)
                ? "SETTINGS SAVED [OK]"
                : "SETTINGS SAVE [{#R}FAILED{##}] code [" + result + "]"); // surface it to the console
    }

    /**
     * TELEM_DEVICE_ID - the controller's own MQTT device id, sent as part of
     * the HELLO burst. MqttTransport.DEFAULT_DEVICE_ID is already correct
     * out of the box (fixed, configured value on both ends - see
     * MqttTransport's class doc), so in normal operation this is a no-op;
     * it only matters as a safety net if the firmware's configured id ever
     * changes without the app being told some other way.
     *
     * @param payload 12-byte NUL-padded ASCII device id.
     * @returns void — applies the device id to MqttTransport as a side effect.
     */
    private void _recvDeviceId(byte[] payload) {                     // applies the controller's own reported MQTT device id
        if (payload.length < 12 || Main.MQTT == null) return;          // malformed payload, or MQTT not yet constructed
        // Fixed 12-byte C buffer, NUL-padded when the id is shorter than 12
        // chars (it always is - "smarttvr4a" is 10) - cut at the first NUL
        // instead of taking all 12 raw bytes, or the padding rides along as
        // literal embedded NUL characters, corrupting every MQTT topic built
        // from this id afterwards (see MqttTransport.getDeviceId()).
        String raw = new String(payload, 0, 12, java.nio.charset.StandardCharsets.US_ASCII); // decode the raw 12-byte field
        int nul = raw.indexOf('\0');                                    // find the first NUL padding byte, if any
        String deviceId = (nul >= 0) ? raw.substring(0, nul) : raw;    // trim at the NUL, or use the whole string
        if (deviceId.isEmpty()) return;                                 // nothing usable
        Log.v("DATA_R", "Device id: " + deviceId);                     // verbose log of the id
        Main.MQTT.setDeviceId(deviceId);                                // apply it to the MQTT transport
    }

    /**
     * LOG - Arduino sent one Term-console log line.
     * Payload: level(u8) + source(u8) + text(rest, UTF-8) - the "str" field
     * type in protocol_table.json means the generator skips codegen for it
     * (same as any "raw" field), so this is hand-decoded, matching
     * DeviceLink.handleLog() on the _rmk_app side. The frame's own SEQ byte
     * covers what the old ASCII format carried as a separate seq field in
     * the text body.
     *
     * @param seq      Frame sequence id (passed through to Main._ConsoleLog).
     * @param payload  level(1) + source(1) + text(rest).
     *
     * Called by: _parseFrame() only.
     * @returns void — forwards the decoded log line to the console as a side effect.
     */
    private void _recvLog(int seq, byte[] payload) {                 // decodes and forwards one console log line
        if (payload.length < 2) return;                                // malformed payload
        int level = payload[0] & 0xFF;                                  // decode the log level
        int src   = payload[1] & 0xFF;                                  // decode the log source
        String text = new String(payload, 2, payload.length - 2, java.nio.charset.StandardCharsets.UTF_8); // decode the UTF-8 message body
        Log.v("DATA_R", "LOG level: " + level + " src: " + src + " text: " + text); // verbose log of the line
        Main._ConsoleLog(level, src, seq, text);                        // forward to the Term console
        Log.i("DATA_R", "LOG lvl [" + level + "] src [" + src + "]");  // log the line's metadata
    }

    /**
     * TELEM_COLOR_SYNC - compressed binary colour delta. Body is a run of
     * records until payload end:
     *   0xF0 FILL  start count r g b        – LEDs [start, start+count) = (r,g,b)
     *   0xF1 SETN  count {idx r g b}…       – 'count' scattered pixels
     * Same record shape as the old ASCII-era 'LK' packet, but the SmartTV
     * RMK firmware picked new marker bytes (AppLink.cpp's LK_OP_FILL/
     * LK_OP_SETN - deliberately high values, safely outside any real LED
     * index) instead of the original's 0x01/0x02 - this parser was a
     * line-for-line port of the old _recvLedColorBin() and got left on the
     * old marker values, so every TELEM_COLOR_SYNC packet was silently
     * rejected ("COLOR SYNC BAD OPCODE [240] at [0]") and no colour ever
     * reached the UI. Confirmed live via logcat before fixing.
     *
     * @param d  Payload bytes (record stream, no 'L''K' prefix anymore -
     *           the opcode itself identifies this).
     *
     * Called by: internal only - _parseFrame().
     * @returns void — applies the decoded LED colors as a side effect.
     */
    private void _recvColorSync(byte[] d) {                          // decodes and applies a compressed LED color delta
        int len = d.length;                                             // total payload length
        Log.v("DATA_R", "Processing color sync, length: " + len);      // verbose log of the payload size
        int i     = 0;                                                  // read cursor into the payload
        int total = 0;                                                  // running count of LEDs updated, for logging
        while (i < len) {                                               // walk the record stream until the payload ends
            int op = d[i++] & 0xFF;                                     // this record's opcode byte
            if (op == 0xF0) {                         // FILL start count r g b
                if (i + 5 > len) break;                                  // truncated record, stop parsing
                int start = d[i++] & 0xFF;                               // first LED index in the run
                int count = d[i++] & 0xFF;                               // number of LEDs in the run
                int r = d[i++] & 0xFF, g = d[i++] & 0xFF, b = d[i++] & 0xFF; // fill color
                Log.v("DATA_R", "FILL op - start: " + start + " count: " + count + " RGB: " + r + "," + g + "," + b); // verbose log of the record
                LED.updateColorBulk(start, count, r, g, b);   // one shot, no per-pixel animator
                total += count;                                          // tally the run into the total
            } else if (op == 0xF1) {                  // SETN count {idx r g b}
                if (i >= len) break;                                     // truncated record, stop parsing
                int count = d[i++] & 0xFF;                               // number of scattered pixels in this record
                Log.v("DATA_R", "SETN op - count: " + count);           // verbose log of the record
                int[]   idx = new int[count];                            // per-pixel LED indices
                int[][] rgb = new int[count][3];                         // per-pixel colors
                int f = 0;                            // valid entries actually read
                for (int k = 0; k < count; k++) {                        // read each {idx,r,g,b} entry
                    if (i + 4 > len) break;           // truncated record
                    idx[f]    = d[i++] & 0xFF;                            // decode this pixel's LED index
                    rgb[f][0] = d[i++] & 0xFF;                            // decode this pixel's red channel
                    rgb[f][1] = d[i++] & 0xFF;                            // decode this pixel's green channel
                    rgb[f][2] = d[i++] & 0xFF;                            // decode this pixel's blue channel
                    f++;                                                  // count this entry as successfully read
                }
                if (f == count) {                                        // every entry was read cleanly
                    LED.updateColors(idx, rgb);                          // apply the full batch
                } else if (f > 0) {                                      // partial batch due to truncation
                    LED.updateColors(java.util.Arrays.copyOf(idx, f),
                                     java.util.Arrays.copyOf(rgb, f));   // apply only the entries actually read
                }
                total += f;                                              // tally the entries into the total
            } else {                                                     // unrecognized record opcode
                Log.i("DATA_R", "COLOR SYNC BAD OPCODE [" + op + "] at [" + (i - 1) + "]"); // log the bad opcode
                break;                                                   // stop parsing, the rest is untrustworthy
            }
        }
        Log.i("DATA_R", "COLOR SYNC LEDS [" + total + "] BYTES [" + len + "]"); // log the overall summary
    }

    /**
     * TELEM_DUAL_COLOR - Arduino returns the saved dual colour.
     * Saves it to the LED dual-colour list and refreshes the UI.
     *
     * Called by: _parseFrame() only.
     *
     * @param payload r1/g1/b1/r2/g2/b2 fields.
     * @returns void — applies the dual color as a side effect.
     */
    private void _recvDualColor(byte[] payload) {                   // applies the reported saved dual color
        if (payload.length < 6) {                                       // malformed payload
            Log.i("DATA_R", "DUAL COLOR PAYLOAD TOO SHORT [" + payload.length + "]"); // log the failure
            return;                                                     // nothing to apply
        }
        ProtocolOpcodes.TelemDualColorPayload d = ProtocolOpcodes.TelemDualColorPayload.unpack(payload, 0); // decode the payload
        Log.v("DATA_R", "Dual color - L: " + d.r1 + "," + d.g1 + "," + d.b1 + " R: " + d.r2 + "," + d.g2 + "," + d.b2); // verbose log of the colors
        LED.addDualColor(d.r1, d.g1, d.b1, d.r2, d.g2, d.b2);          // apply it to LEDManager
        Log.i("DATA_R", "DUAL COLOR [" + d.r1 + " " + d.g1 + " " + d.b1
                + "] <> [" + d.r2 + " " + d.g2 + " " + d.b2 + "]");    // log the applied colors
        Main._Console(true, "◄◄",
                "DUAL COLOR [" + d.r1 + "," + d.g1 + "," + d.b1
                + "] -- [" + d.r2 + "," + d.g2 + "," + d.b2 + "]");    // surface it to the console
    }

    /**
     * TELEM_MAX_BRIGHTNESS - Arduino reports the maximum allowed brightness.
     * Updates the brightness SeekBar maximum in LED.
     *
     * @param payload brightness field, the new ceiling.
     * @returns void — applies the brightness ceiling as a side effect.
     */
    private void _recvMaxBrightness(byte[] payload) {                // applies the reported maximum LED brightness
        if (payload.length < 1) return;                                // malformed payload
        int brightness = payload[0] & 0xFF;                             // decode the max brightness value
        Log.v("DATA_R", "Max brightness value: " + brightness);        // verbose log of the value
        LED.setMaxBrightness(brightness);                               // apply it to LEDManager
        Log.i("DATA_R", "MAX BRIGHTNESS [" + brightness + "]");        // log the applied value
        Main._Console(true, "◄◄", "MAX BRIGHTNESS [{#Y}" + brightness + "{##}]"); // surface it to the console
    }

    /**
     * TELEM_SETTINGS_FULL - all 50 settings in one push (id = array index,
     * no id byte needed - see protocol_table.json's note on this opcode).
     *
     * @param payload one value byte per setting, indexed by position.
     * @returns void — applies every setting value as a side effect.
     */
    private void _recvSettingsFull(byte[] payload) {                 // applies a full settings dump (all ids at once)
        Log.v("DATA_R", "Processing full settings, length: " + payload.length); // verbose log of the payload size
        StringBuilder validLog = new StringBuilder("SETTINGS ");       // accumulator for the applied-settings summary log
        for (int id = 0; id < payload.length; id++) {                  // walk every byte, its position IS its setting id
            int value = payload[id] & 0xFF;                             // decode this setting's value
            _applyOneSetting(id, value, validLog);                      // apply it, appending to the summary log
        }
        Log.i("DATA_R", validLog.toString());                          // log the full applied-settings summary
    }

    /**
     * TELEM_SETTINGS_ONE - a single setting value (e.g. answering SETTINGS_READ_ONE).
     *
     * @param payload id + value fields.
     * @returns void — applies the single setting value as a side effect.
     */
    private void _recvSettingsOne(byte[] payload) {                  // applies a single reported setting value
        if (payload.length < 2) return;                                // malformed payload
        ProtocolOpcodes.TelemSettingsOnePayload s = ProtocolOpcodes.TelemSettingsOnePayload.unpack(payload, 0); // decode the payload
        StringBuilder log = new StringBuilder("SETTING ");             // accumulator for the applied-setting summary log
        _applyOneSetting(s.id, s.value, log);                          // apply it
        Log.i("DATA_R", log.toString());                               // log the applied setting
    }

    /**
     * Shared by _recvSettingsFull()/_recvSettingsOne(): validate, clamp,
     * apply one {id,value} pair to SET, and fire the same downstream LED
     * notifications the ASCII-era _recvSettings() did.
     *
     * @param id    Setting id (Arduino/EEPROM identity).
     * @param value Raw reported value, clamped before applying.
     * @param log   Shared StringBuilder to append this setting's summary to.
     * @returns void — validates, clamps, and applies one setting as a side effect.
     */
    private void _applyOneSetting(int id, int value, StringBuilder log) { // validates, clamps, and applies one {id,value} setting pair
        if (SET.isValidId(id)) {                                        // only apply known setting ids
            SettingInfo si = SET.getSettingInfo(id);                    // this setting's metadata
            if (si.maxValue() > 1) {                                    // not a plain boolean switch - clamp against real bounds
                if (value < si.minValue()) value = si.minValue();       // clamp to the minimum
                else if (value > si.maxValue()) value = si.maxValue();  // clamp to the maximum
            }
            SET.applyReceivedSetting(id, value);                        // commit the value into SettingsManager
            // No HB view refresh needed for SET_HB_Dual anymore - HB's
            // dual/solid rendering is derived purely from comparing its
            // real wire-60/61 colours (see updateHeartbeatPattern()), never
            // from this setting, so toggling it alone has no visual effect
            // on HB's own view until an actual colour change follows.
            if (id == SET.SET_HB_Effect || id == SET.SET_HB_EffectSpeed || id == SET.SET_TvOnHBEffect) { // these ids affect HB's animation
                LED.notifyHBSettingChanged(id);                          // notify LEDManager to refresh HB
            }
            if (id == SET.SET_MotionRandomColor) LED.notifyMotionRandomSettingChanged(); // this id affects motion's random-color behavior
            log.append("[").append(id).append(":").append(value).append("] "); // append this setting's summary
        } else {                                                         // unknown setting id
            Log.i("DATA_R", "SETTING [" + id + "] NOT FOUND");         // log the rejection
        }
    }

    /**
     * TELEM_STATUS - Arduino reports core system status: tv/motion/udpraw
     * (ambilight)/ambient/diffuser_summary, one byte each.
     *
     * Called by: _parseFrame() only.
     *
     * @param payload tv/motion/udpraw/ambient/diffuser_summary fields.
     * @returns void — applies the core status fields as a side effect.
     */
    private void _recvStatus(byte[] payload) {                       // applies the core system status packet
        if (payload.length < 5) {                                       // malformed payload
            Log.i("DATA_R", "STATUS PAYLOAD TOO SHORT [" + payload.length + "]"); // log the failure
            return;                                                     // nothing to apply
        }
        ProtocolOpcodes.TelemStatusPayload s = ProtocolOpcodes.TelemStatusPayload.unpack(payload, 0); // decode the payload
        Log.i("DATA_R", "STATUS [tv=" + s.tv + " motion=" + s.motion + " udpraw=" + s.udpraw
                + " ambient=" + s.ambient + " dif=" + s.diffuser_summary + "]"); // log the full status
        STS.applyStatus(s.tv, s.motion, s.udpraw, s.ambient, s.diffuser_summary); // apply it to StatusManager
        // No explicit HB refresh needed here either - a TV on/off edge that
        // actually changes HB's real colour arrives via its own wire-60/61
        // push (AppLink.cpp's flushColorSync()), which repaints on its own.
    }

    /**
     * TELEM_PARFUM_REMAINING - Arduino relays the diffuser's parfum-mode
     * remaining minutes (0 = parfum inactive). Stored in STS so the
     * long-press parfum popup opens with the live value.
     *
     * Called by: _parseFrame() only.
     *
     * @param payload minutes field.
     * @returns void — applies the parfum-remaining minutes as a side effect.
     */
    private void _recvParfum(byte[] payload) {                       // applies the diffuser's parfum-remaining minutes
        if (payload.length < 2) return;                                // malformed payload
        ProtocolOpcodes.TelemParfumRemainingPayload p = ProtocolOpcodes.TelemParfumRemainingPayload.unpack(payload, 0); // decode the payload
        Log.v("DATA_R", "Parfum minutes: " + p.minutes);               // verbose log of the value
        Log.i("DATA_R", "PARFUM [" + p.minutes + " min]");             // log the value
        STS.applyParfumRemaining(p.minutes);                            // apply it to StatusManager
    }

    /**
     * TELEM_DIFFUSER_USAGE - diffuser usage/refill stats, relayed by the
     * SmartTV: accumulated (mode-weighted) minutes since the last refill,
     * rolling average completed-cycle minutes, refill history count
     * (0-10), and lifetime refill count. Drives the top-left refill badge
     * (icon tint, percent, fill bar) via STS.
     *
     * Called by: _parseFrame() only.
     *
     * @param payload accum_min/avg_min/refill_count/lifetime_refills fields.
     * @returns void — applies the diffuser usage stats as a side effect.
     */
    private void _recvDiffuserUsage(byte[] payload) {                // applies diffuser usage/refill statistics
        if (payload.length < 7) {                                       // malformed payload
            Log.i("DATA_R", "DIFFUSER USAGE PAYLOAD TOO SHORT [" + payload.length + "]"); // log the failure
            return;                                                     // nothing to apply
        }
        ProtocolOpcodes.TelemDiffuserUsagePayload u = ProtocolOpcodes.TelemDiffuserUsagePayload.unpack(payload, 0); // decode the payload
        Log.i("DATA_R", "DIFFUSER USAGE [accum=" + u.accum_min + "min avg=" + u.avg_min
                + "min refills=" + u.refill_count + "/10 total=" + u.lifetime_refills + "]"); // log the full stats
        STS.applyDiffuserUsage(u.accum_min, u.avg_min, u.refill_count, u.lifetime_refills); // apply them to StatusManager
    }

    /**
     * TELEM_LIVE_MONITOR - DBG > REALTIME popup's 4-channel live dashboard
     * frame, pushed by the board every ~200ms while a SET_LIVE_MONITOR
     * arm is active. Deliberately NOT routed through StatusManager (this
     * is ephemeral live-debugging data, not persistent device state) -
     * just decoded and forwarded to whichever popup is currently
     * listening via LiveMonitorBridge, silently dropped if nobody is
     * (expected for the few stray frames that can arrive right after a
     * popup closes, before the board's own disarm takes effect).
     *
     * Called by: _parseFrame() only.
     *
     * @param payload tv_pin_raw/tv_pin_state/motion_com/motion_bed/light_raw/light_bracket/rssi_dbm/free_ram fields.
     * @returns void — forwards the decoded frame to LiveMonitorBridge as a side effect.
     */
    private void _recvLiveMonitor(byte[] payload) {                   // decodes + forwards one live-monitor frame
        if (payload.length < ProtocolOpcodes.TelemLiveMonitorPayload.SIZE) { // malformed/truncated payload
            Log.i("DATA_R", "LIVE MONITOR PAYLOAD TOO SHORT [" + payload.length + "]"); // log the failure
            return;                                                     // nothing to forward
        }
        ProtocolOpcodes.TelemLiveMonitorPayload p = ProtocolOpcodes.TelemLiveMonitorPayload.unpack(payload, 0); // decode the payload
        LiveMonitorBridge.dispatch(p);                                  // forward to whichever popup is currently listening, if any
    }

    /**
     * TELEM_DIFFUSER_STATUS - broader status push (mode/strip/parfum/usage/
     * avg/refills all in one frame). Fans out to the same STS methods the
     * separate TELEM_PARFUM_REMAINING/TELEM_DIFFUSER_USAGE frames feed, so
     * a direct DIFFUSER_STATUS_QUERY reply (see DataSend.sendDiffuserStatus())
     * updates exactly the same UI state either way.
     *
     * Called by: _parseFrame() only.
     *
     * @param payload mode/strip/parfum_min/usage_min/avg_min/refill_count/lifetime_refills fields.
     * @returns void — applies the broader diffuser status as a side effect.
     */
    private void _recvDiffuserStatus(byte[] payload) {               // applies a broader combined diffuser status push
        if (payload.length < ProtocolOpcodes.TelemDiffuserStatusPayload.SIZE) { // malformed payload
            Log.i("DATA_R", "DIFFUSER STATUS PAYLOAD TOO SHORT [" + payload.length + "]"); // log the failure
            return;                                                     // nothing to apply
        }
        ProtocolOpcodes.TelemDiffuserStatusPayload d = ProtocolOpcodes.TelemDiffuserStatusPayload.unpack(payload, 0); // decode the payload
        Log.i("DATA_R", "DIFFUSER STATUS [mode=" + d.mode + " strip=" + d.strip + " parfum=" + d.parfum_min
                + "min usage=" + d.usage_min + "min avg=" + d.avg_min + "min refills=" + d.refill_count
                + "/10 total=" + d.lifetime_refills + " forced_shutdown=" + d.forced_shutdown + "]"); // log the full status
        STS.applyParfumRemaining(d.parfum_min);                         // fan out to the parfum-remaining handler
        STS.applyDiffuserUsage(d.usage_min, d.avg_min, d.refill_count, d.lifetime_refills); // fan out to the usage-stats handler
        STS.applyDiffuserForceShutdown(d.forced_shutdown != 0);        // fan out to the force-shutdown lock handler
    }

    /**
     * TELEM_DIFFUSER_HISTORY - full refill-cycle history, sent only on
     * demand (see DataSend.sendDiffuserHistory()) and never cached by
     * SmartTV, which just relays the diffuser's reply straight through.
     * Payload: count(u8) + up to 10x minutes(u16) - a "raw" field (variable
     * length), hand-decoded here same as every other raw opcode.
     *
     * Called by: _parseFrame() only.
     *
     * @param payload count + up to 10 big-endian u16 minute entries.
     * @returns void — applies the refill-cycle history as a side effect.
     */
    private void _recvDiffuserHistory(byte[] payload) {              // decodes and applies the full refill-cycle history
        if (payload.length < 1) return;                                // malformed payload
        int count = payload[0] & 0xFF;                                  // number of valid history entries
        int[] minutes = new int[10];                                    // fixed 10-slot history array
        int pos = 1;                                                     // read cursor into the payload
        for (int i = 0; i < 10 && pos + 2 <= payload.length; i++) {    // walk up to 10 big-endian u16 entries
            minutes[i] = ((payload[pos] & 0xFF) << 8) | (payload[pos + 1] & 0xFF); // decode this entry's minutes
            pos += 2;                                                    // advance past this entry
        }
        Log.i("DATA_R", "DIFFUSER HISTORY [" + count + "/10] " + java.util.Arrays.toString(minutes)); // log the full history
        STS.applyDiffuserHistory(count, minutes);                      // apply it to StatusManager
    }

    /**
     * TELEM_LUX - Arduino reports the classified lux level (1..5). The
     * rolling average was dropped. Delegates the animated update to STS.
     *
     * @param payload lux level, 1..5.
     * @returns void — applies the classified lux level as a side effect.
     */
    private void _recvLux(byte[] payload) {                          // applies the classified ambient lux level
        if (payload.length < 1) {                                       // malformed payload
            Log.i("DATA_R", "LUX PAYLOAD TOO SHORT [" + payload.length + "]"); // log the failure
            return;                                                     // nothing to apply
        }
        int lux = payload[0] & 0xFF;                                    // decode the lux level
        Log.v("DATA_R", "Lux level: " + lux);                          // verbose log of the value
        STS.applyLux(lux);                                              // apply it to StatusManager
    }

    /**
     * TELEM_DEBUG_FLAGS - current runtime debug/verbose masks (see
     * DebugConfig.h), bit i = SettingsManager.SET_DebugFlagModule[i]'s
     * tier is live. Sent in reply to DEBUG_FLAGS_QUERY and after every
     * SET_DEBUG_FLAGS - forwarded straight to MainActivity's debug-flags
     * popup (if open) so it stays in sync without polling.
     *
     * @param payload normal_mask + verbose_mask fields.
     * @returns void — forwards the debug-flags masks to MainActivity as a side effect.
     */
    private void _recvDebugFlags(byte[] payload) {                   // applies fresh runtime debug/verbose flag masks
        if (payload.length < ProtocolOpcodes.TelemDebugFlagsPayload.SIZE) { // malformed/truncated payload
            Log.i("DATA_R", "DEBUG FLAGS PAYLOAD TOO SHORT [" + payload.length + "]"); // log the failure
            return;                                                     // nothing to apply
        }
        ProtocolOpcodes.TelemDebugFlagsPayload p = ProtocolOpcodes.TelemDebugFlagsPayload.unpack(payload, 0); // decode the payload
        Log.v("DATA_R", "Debug flags - normal [" + p.normal_mask + "] verbose [" + p.verbose_mask + "]"); // verbose log of the masks
        Main.applyDebugFlags(p.normal_mask, p.verbose_mask);           // forward to MainActivity's popup/cache
    }

    // ========================================================
    //  Connection status management
    // ========================================================

    /**
     * Live-status flavour: CLOUD MODE when the controller is reached over MQTT
     * (no local WiFi), otherwise the local Connected (IP:port) label. Call on
     * every liveness confirmation so the top label tracks the active transport.
     *
     * Called by: internal _parseFrame() (every recognized local-UDP or
     * cloud frame) and MqttTransport.connect()'s success callback (broker
     * session just came up - may still resolve to CloudNoReply below).
     * @returns void — pushes the correct live-status label as a side effect.
     */
    public void _confirmLive() {                                     // pushes the correct live-status label from current state
        Log.v("DATA_R", "Confirming live status");                     // verbose log of the confirmation
        Main._ClearBootLoading();   // first real confirmation - stop waiting on the 10s timeout
        Main._CancelTransportFallback(); // any transport answered - stop the UDP->MQTT fallback timer
        // NOTE: this also fires right after the MQTT SESSION connects (see
        // MqttTransport.connect()), before the board has said anything -
        // isMqttArduinoAlive() (not just _MqttConnected()) is what keeps
        // that case from claiming "CLOUD MODE" with nothing on the other end.
        if (Main._UDP_Available())         _setStatus(Status.Connected); // local UDP proven live
        else if (isMqttArduinoAlive())      _setStatus(Status.Cloud);   // board confirmed reachable over cloud
        else                                _setStatus(Status.CloudNoReply); // broker session up, board silent
    }

    /**
     * Applies a new connection status, updating the label + effects only on
     * an actual change.
     *
     * Called by: _confirmLive() and the timeoutRunnable watchdog (internal),
     * MainActivity._refreshTransportStatus() (periodic supervisor tick and
     * onResume()), and MqttTransport's connectionLost() callback (drops the
     * CLOUD label if the broker session dies while off-WiFi).
     *
     * @param status New connection status to apply.
     * @returns void — updates the status label and connect-info effects as a side effect.
     */
    public void _setStatus(Status status) {                          // applies a new connection status to the UI
        if (status == currentStatus) return;   // no change
        Log.v("DATA_R", "Status changing from " + currentStatus + " to " + status); // verbose log of the transition
        currentStatus = status;                                        // commit the new status

        switch (status) {                                               // update the label + console line per status
            case NoWifi:                                                 // no WiFi at all
                Main.TEXT_ConnectInfo.setText("~~ NO WIFI ~~");         // update the status label
                Main._Console(true, "--", "{#R}NO WIFI{##}");          // log the transition
                break;
            case Connected:                                              // local UDP proven live
                Main.TEXT_ConnectInfo.setText(
                        "~~ " + DataSend.ARDUINO_IP + ":" + DataSend.ARDUINO_PORT + " ~~"); // show the board's IP:port
                Main._Console(true, "--",
                        "CONNECT {#G}" + DataSend.ARDUINO_IP
                        + "{##}:{#Y}" + DataSend.ARDUINO_PORT + "{##}"); // log the transition
                break;
            case Cloud:                                                  // board confirmed reachable over MQTT
                // Reached over the HiveMQ cloud link (local UDP isn't the active transport).
                Main.TEXT_ConnectInfo.setText("~~ CLOUD MODE ~~");      // update the status label
                Main._Console(true, "☁", "{#G}CLOUD MODE{##}");        // log the transition
                break;
            case CloudNoReply:                                          // broker session up, board silent
                // Broker session is up (phone reached HiveMQ), but the board
                // itself has not actually replied over it - distinct from a
                // genuine "CLOUD MODE" so this doesn't read as connected.
                Main.TEXT_ConnectInfo.setText("~~ CLOUD - NO REPLY ~~"); // update the status label
                Main._Console(true, "☁", "{#R}CLOUD - NO REPLY{##}");  // log the transition
                break;
            case ConnectionLost:                                        // was live, went silent past the loss threshold
                Main.TEXT_ConnectInfo.setText("~~ CONNECTION LOST ~~"); // update the status label
                Main._Console(true, "--", "{#R}CONNECTION LOST{##}");  // log the transition
                break;
            case NoConnection:                                          // socket bind/init failed
                Main.TEXT_ConnectInfo.setText("~~ NO CONNECTION ~~");  // update the status label
                Main._Console(true, "--", "{#R}NO CONNECTION{##}");    // log the transition
                break;
        }

        // Re-apply the right effect for the new status - neon flicker while
        // genuinely reachable (Connected/Cloud), sliding red scanline
        // otherwise. Always stop both first: switching straight from one
        // active effect to the other (e.g. Connected -> NoWifi) must not
        // leave the old animator running underneath the new one.
        Main._NeonFlickerOFF(Main.TEXT_ConnectInfo);                    // stop the neon-flicker effect unconditionally
        Main._ScanlineOFF();                                            // stop the scanline effect unconditionally
        boolean reachable = (status == Status.Connected || status == Status.Cloud); // whether the new status counts as "reachable"
        if (!reachable) Main.clearPowerInfo();                          // no link: dashes instead of an old supply reading
        Main.updateWifiSignal(reachable ? -rssi : 0, wifiState);        // no link: icons show "down", back online: last known signal
        if (reachable) {                                                 // genuinely connected
            Main._NeonFlickerON(Main.TEXT_ConnectInfo);                 // start the neon-flicker effect
        } else {                                                         // not reachable
            Main._ScanlineON();                                         // start the scanline effect
        }
    }
}
package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        DataSend.java
 * Description: Alias: DATAs. Shared outgoing command layer for the
 *              Arduino controller - builds every binary v1 protocol frame
 *              (01_PROTOCOL.md) and hands it to the private _send()
 *              worker, which runs on a background thread so the UI is
 *              never blocked. NOT UDP-only: _transmit() picks whichever
 *              transport is actually live, local UDP directly or MQTT
 *              (see MqttTransport/MQTT) over the HiveMQ cloud link when
 *              off-WiFi. sendWelcomeUdpDirect() / _transmitUdpDirect()
 *              are the one deliberate exception - they always go out over
 *              the raw local socket, bypassing the transport pick,
 *              because that's what probes whether local UDP is reachable
 *              at all.
 *
 *              PROTOCOL ADAPTATION (from the original ASCII "#SS&lt;cmd&gt;"
 *              scheme): Every public sendX() method here keeps its
 *              ORIGINAL name and signature - every caller (LEDManager,
 *              SettingsManager, StatusManager, MainActivity, popups) is
 *              unchanged. What changed is internal only: each method now
 *              builds a binary Frame (MAGIC/FLAGS/SEQ/OPCODE/payload/CRC8)
 *              via com.fuzz.colors.protocol.Frame and the GENERATED
 *              com.fuzz.colors.protocol.ProtocolOpcodes codec, instead of
 *              an ASCII command string. The sequence id that used to be
 *              hand-encoded into a "#SS" envelope is now just the frame's
 *              own SEQ byte - no separate envelope needed. ACK result
 *              codes are numerically IDENTICAL 0-7 to the old scheme (0
 *              ok/1 clamped/2 rejected/3 blocked/4 locked/5
 *              no-water-or-unreachable/6 unsupported/7
 *              mqtt-auth-failed-or-unauthorized) plus a new 8
 *              (VERSION_MISMATCH) - see protocol_table.json's
 *              ack_results, deliberately kept ordinal-compatible when the
 *              binary protocol was designed.
 *
 *              How to use:
 *                1. Instantiate once inside Main (MainActivity):
 *                     DATAs = new DataSend(this);
 *                2. Pass the shared DatagramSocket AFTER it is created
 *                   by DATAr (DataReceive):
 *                     DATAs.setSocket(DATAr.getSocket());
 *                3. Call any public method from Main, LED, SET, or STS:
 *                     DATAs.sendColor(r, g, b);
 *                     DATAs.sendBrightness(progress);
 *
 *              References used here (short aliases):
 *                Main = MainActivity, DATAs = DataSend (this class),
 *                DATAr = DataReceive, LED = LEDManager, SET = SettingsManager,
 *                STS = StatusManager
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.os.Handler;                                            // marshals ACK bookkeeping onto the main looper
import android.os.Looper;                                             // main-thread looper for the ACK handler
import android.util.Log;                                              // diagnostic logging throughout every send path

import java.net.DatagramPacket;                                       // outgoing UDP packets
import java.net.DatagramSocket;                                       // the shared UDP socket, injected from DataReceive
import java.net.InetAddress;                                          // resolves the Arduino's IP for sends
import java.nio.charset.StandardCharsets;                             // UTF-8 encoding for MQTT credential payloads
import java.util.HashMap;                                             // pending-ACK map, keyed by sequence id
import java.util.concurrent.ExecutorService;                          // single background worker for all sends
import java.util.concurrent.Executors;                                // factory for the send worker

import com.fuzz.colors.protocol.Frame;                                // binary v1 frame builder
import com.fuzz.colors.protocol.ProtocolOpcodes;                      // opcode constants and payload pack/unpack

public class DataSend {                                               // outgoing command layer for the Arduino controller

    // --------------------------------------------------------
    // Constants – must match the Arduino firmware
    // --------------------------------------------------------
    /**
     * SINGLE SOURCE OF TRUTH for the board's address. Change the Arduino IP/port
     * HERE ONLY — DataReceive (socket bind + status display) references these,
     * so there is no second copy to keep in sync.
     */
    public static final String ARDUINO_IP   = "192.168.1.202";       // target Arduino IP address

    public static final int    ARDUINO_PORT = 8472;                  // target Arduino UDP port (also the local receive-bind port)

    /**
     * Parfum-mode dispense patterns, parallel to PARFUM_MODE_VALUES.
     * "off" and the "after sleep" entries from the MODE TV/MOTION/UDPRAW/
     * AMBIENT/IDLE settings enum don't apply to a manual timed Parfum run,
     * so only the two live choices are exposed here.
     */
    public static final String[] PARFUM_MODES = { "CONTINUOUS", "10 SEC" }; // Parfum-mode dispense pattern display names

    /**
     * Wire value per PARFUM_MODES entry - matches the shared dispense-mode
     * enum (0=off · 1=continuous · 2=10 sec · 3=2h after sleep · 4=4h after
     * sleep) so the Arduino can reuse its existing MODE TV/MOTION handling.
     */
    public static final int[] PARFUM_MODE_VALUES = { 1, 2 };         // wire values matching PARFUM_MODES, index-parallel

    // --------------------------------------------------------
    // ACK reliability layer
    // Every command goes out as a binary frame with ACK_REQ set and a real
    // SEQ byte; the controller answers an ACK frame (opcode=ACK, IS_ACK
    // flag set, same seq, payload[0]=result). Un-ACKed commands are
    // retransmitted, then reported as NO ACK. Set ACK_ENABLED = false to
    // restore legacy fire-and-forget.
    // Result codes: 0 ok · 1 clamped · 2 rejected · 3 blocked · 4 locked ·
    //               5 unreachable (no water/no resp) · 6 unsupported ·
    //               7 unauthorized (mqtt auth failed) · 8 version mismatch.
    // Diffuser-relayed opcodes and the test-diffuser/test-lux opcodes get a
    // wider per-try window - see EXT_ACK_TIMEOUT_MS below.
    // --------------------------------------------------------
    public static final boolean ACK_ENABLED     = true;              // master switch, false = legacy fire-and-forget
    public static final int     ACK_TIMEOUT_MS  = 350;               // milliseconds to wait for an ACK before retransmitting
    public static final int     ACK_MAX_RETRIES = 2;                 // extra sends after the first before a command is declared un-ACKed

    /**
     * Per-try ACK wait for opcodes the controller can't answer inside the
     * generic budget: every DIFFUSER_* opcode (relayed through the diffuser
     * unit - the controller doesn't ACK these itself, it waits for the
     * diffuser's own reply and forwards that) plus SET_TEST_DIFFUSER/
     * SET_TEST_LUX (handled locally but share a path that can briefly block
     * the controller's loop past the generic budget). Same retry count as
     * everything else, just a wider per-try window so a merely-slow reply
     * doesn't misreport NO ACK.
     */
    private static final int    EXT_ACK_TIMEOUT_MS = 3000;           // wider per-try ACK window for relayed/blocking opcodes

    /**
     * Per-try ACK wait for SET_MQTT_CREDENTIALS alone - wider than
     * EXT_ACK_TIMEOUT_MS because the firmware handler doesn't just apply
     * locally, it performs a REAL blocking MQTT connect() against the
     * broker to verify the candidate pair before ACKing at all. Worst case
     * ~8s for the TLS handshake + CONNACK wait, plus round-trip margin.
     */
    private static final int    MQTTCRED_ACK_TIMEOUT_MS = 9000;      // widest ACK window, for the live-verify MQTT credential opcode

    /**
     * True for opcodes needing the wider EXT_ACK_TIMEOUT_MS budget instead
     * of the generic one. See EXT_ACK_TIMEOUT_MS above.
     *
     * @param opcode Opcode to check.
     * @returns True if this opcode needs the wider ACK window.
     */
    private static boolean _needsExtendedAckWindow(byte opcode) {   // true for opcodes needing wider ACK timeout
        if (opcode == ProtocolOpcodes.Opcode.SET_TEST_DIFFUSER || opcode == ProtocolOpcodes.Opcode.SET_TEST_LUX) return true; // locally-handled but potentially blocking opcodes
        return opcode == ProtocolOpcodes.Opcode.DIFFUSER_STATUS_QUERY
            || opcode == ProtocolOpcodes.Opcode.DIFFUSER_HISTORY_QUERY
            || opcode == ProtocolOpcodes.Opcode.DIFFUSER_HISTORY_REMOVE
            || opcode == ProtocolOpcodes.Opcode.DIFFUSER_MANUAL_REFILL
            || opcode == ProtocolOpcodes.Opcode.DIFFUSER_SHUTDOWN
            || opcode == ProtocolOpcodes.Opcode.DIFFUSER_FORCE_SHUTDOWN
            || opcode == ProtocolOpcodes.Opcode.DIFFUSER_TURN_ON
            || opcode == ProtocolOpcodes.Opcode.DIFFUSER_PARFUM_START
            || opcode == ProtocolOpcodes.Opcode.DIFFUSER_PARFUM_CANCEL;   // every diffuser-relayed opcode
    }

    /**
     * Resolves the per-try ACK timeout for an opcode - the widest
     * applicable budget.
     *
     * @param opcode Opcode to resolve a timeout for.
     * @returns The per-try ACK timeout, ms.
     */
    private static int _ackTimeoutFor(byte opcode) {                // resolves per-try ACK timeout for an opcode
        if (opcode == ProtocolOpcodes.Opcode.SET_MQTT_CREDENTIALS) return MQTTCRED_ACK_TIMEOUT_MS; // widest budget for the credential verify opcode
        return _needsExtendedAckWindow(opcode) ? EXT_ACK_TIMEOUT_MS : ACK_TIMEOUT_MS; // wider budget for relayed opcodes, generic otherwise
    }

    /**
     * Callback for a command whose ACK result needs to drive follow-up UI
     * logic beyond the generic console log (e.g. reopening the credentials
     * popup on APP_ACK_UNAUTHORIZED). Optional - most sendX() methods don't
     * pass one, and _reportResult()'s generic console line always still runs.
     */
    public interface AckCallback {                                   // optional per-command ACK result hook
        void onResult(int result);
    }

    // --------------------------------------------------------
    // References
    // --------------------------------------------------------
    /**
     * Back-reference to Main so we can call:
     *   Main._LoadingBar()       – show spinner after every send
     *   Main._LoadingBarResult() – stop spinner tinted per ACK result
     *   Main._Console()          – log messages to the debug view
     *   Main._UDP_Available()    – guard against sending without socket
     */
    private final MainActivity Main;                                  // back-reference to the hosting activity

    /**
     * Shared DatagramSocket.
     * Created by DATAr (DataReceive) and injected via setSocket().
     * DATAs never owns or closes this socket.
     */
    private DatagramSocket socket;                                   // shared UDP socket, injected from DataReceive

    /**
     * Single persistent worker backing every outgoing send (see _transmit()/
     * _transmitUdpDirect()), replacing a dedicated "new Thread()" per packet.
     * A UDP sock.send() never blocks meaningfully (no round-trip, just handing
     * the datagram to the kernel), so serializing all sends through one
     * long-lived thread costs nothing in practice while removing the
     * create/run/teardown overhead of spinning up a fresh Thread for every
     * colour tap, brightness drag tick, and settings change - and, as a
     * side effect, makes send order deterministic instead of racing N
     * independently-started threads against each other. Same pattern as
     * BackgroundPopup.IO.
     */
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(); // single persistent worker for every outgoing send

    // --------------------------------------------------------
    // ACK bookkeeping (all touched on the main looper only)
    // --------------------------------------------------------
    private int seq = 1;                                              // rolling command sequence id, 0-255, started at 1 to avoid seq-0 confusion

    private final HashMap<Integer, Pending> pending = new HashMap<>(); // in-flight commands awaiting an ACK, keyed by sequence id

    private final Handler ack = new Handler(Looper.getMainLooper()); // main-thread handler for timeouts, retries and pending-map access

    /** One in-flight command awaiting its ACK. */
    private static final class Pending {                             // one in-flight command awaiting its ACK
        final int seq;          // sequence id echoed by the controller
        final byte[] frame;     // full wire frame (for retransmit)
        final String label;     // human label for console/log (the opcode name)
        final int timeoutMs;    // per-try wait before retransmit/give-up, see _ackTimeoutFor()
        final AckCallback callback; // optional result hook beyond the generic console log, or null
        int triesLeft;          // remaining retransmits
        Runnable timeout;       // scheduled timeout runnable

        /**
         * Creates one pending-command record.
         *
         * @param seq        Sequence id echoed by the controller.
         * @param frame      Full wire frame, kept for retransmit.
         * @param label      Human label for console/log (the opcode name).
         * @param timeoutMs  Per-try wait before retransmit/give-up.
         * @param triesLeft  Remaining retransmit attempts.
         * @param callback   Optional result hook, or null.
         */
        Pending(int seq, byte[] frame, String label, int timeoutMs, int triesLeft, AckCallback callback) { // stores this pending command's bookkeeping
            this.seq = seq;                                            // store sequence id
            this.frame = frame;                                        // store the frame for retransmit
            this.label = label;                                        // store the human-readable label
            this.timeoutMs = timeoutMs;                                 // store the per-try timeout
            this.triesLeft = triesLeft;                                 // store remaining retries
            this.callback = callback;                                   // store optional result callback
        }
    }

    // --------------------------------------------------------
    // Constructor
    // --------------------------------------------------------
    /**
     * Creates the sender bound to its host activity.
     *
     * @param main The running MainActivity instance (alias: Main). Must not be null.
     */
    public DataSend(MainActivity main) {                            // stores the owning activity
        this.Main = main;                                             // save activity back-reference
    }

    // --------------------------------------------------------
    // Socket management
    // --------------------------------------------------------
    /**
     * Injects the shared DatagramSocket created by DATAr. Call this
     * after DATAr has successfully opened the socket.
     *
     * Called by: MainActivity (onCreate init, and again on every local
     * reconnect in _connectTransport()).
     *
     * @param socket Open, non-null DatagramSocket.
     * @returns void — stores the socket reference.
     */
    public void setSocket(DatagramSocket socket) {                  // injects shared UDP socket
        Log.v("DATA_S", "Socket injected");                            // log the injection
        this.socket = socket;                                          // store the shared socket
    }

    /**
     * Stops ioExecutor's worker thread. Without this, an Activity
     * recreation that doesn't go through process death (e.g. a config
     * change not listed in AndroidManifest's android:configChanges) would
     * leak the old DataSend's executor thread every time a new one is
     * constructed.
     *
     * Note: does not touch the shared socket - DATAr (DataReceive) owns
     * and closes that.
     *
     * Called by: MainActivity.onDestroy().
     *
     * @returns void — shuts down the send worker.
     */
    public void shutdown() {                                        // stops the send-worker executor thread
        ioExecutor.shutdown();                                         // stop accepting/running further send tasks
    }

    // --------------------------------------------------------
    // Private core sender
    // --------------------------------------------------------
    /**
     * Background-thread UDP send worker, via the shared ioExecutor so
     * the UI thread is never blocked. Shows the loading spinner on
     * success.
     *
     * Called by: internal only - every ACK'd public sendX() method below.
     *
     * @param opcode  Opcode to send.
     * @param payload Payload bytes, may be null.
     * @returns void — sends a sequenced/ACKed command frame.
     */
    private void _send(final byte opcode, final byte[] payload) {  // sends a sequenced/ACKed command frame
        _send(opcode, payload, null);                                  // delegate to the callback-accepting overload
    }

    /**
     * Same as _send(opcode, payload), but with an optional callback
     * invoked with the ACK result code once resolved - for commands
     * whose caller needs to react to a specific result beyond the
     * generic console log (e.g. reopening the credentials popup on
     * APP_ACK_UNAUTHORIZED).
     *
     * Called by: internal only - _send(byte,byte[]) (callback=null) and
     * sendMqttCredentials() (callback set).
     *
     * @param opcode   Opcode to send.
     * @param payload  Payload bytes, may be null.
     * @param callback Optional result hook, or null.
     * @returns void — sends an ACKed command with result callback.
     */
    private void _send(final byte opcode, final byte[] payload, final AckCallback callback) { // sends ACKed command with result callback
        Log.v("DATA_S", "Sending: " + ProtocolOpcodes.opcodeName(opcode)); // verbose log of the outgoing opcode

        // Guard – do nothing if socket/wifi not available
        if (!Main._TransportAvailable()) {                              // no transport can carry this command
            Log.i("DATA_ERR", "NOT AVAILABLE");                        // log the failure
            Log.v("DATA_S", "Transport not available");                // verbose log detail
            Main._Console(false, "--", "{#R}NOT AVAILABLE{##}");      // surface to the in-app console
            return;                                                     // nothing to send
        }

        // Legacy mode – no sequencing, no retry
        if (!ACK_ENABLED) {                                             // ACK layer disabled, legacy fire-and-forget
            _transmit(Frame.build(opcode, 0, 0, payload));              // build and send an unsequenced frame
            Main.runOnUiThread(() -> Main._LoadingBar(true));          // show the loading spinner
            return;                                                     // done, no ACK bookkeeping needed
        }

        // Sequenced send: build the frame with ACK_REQ + a real SEQ byte,
        // register as pending, arm retransmit. Bookkeeping is marshalled
        // onto the main looper so the pending map needs no locking.
        ack.post(() -> {                                                 // marshal bookkeeping onto the main looper
            final int s = seq = (seq + 1) & 0xFF;                       // advance and wrap the rolling sequence id
            final byte[] frame = Frame.build(opcode, s, ProtocolOpcodes.Flag.ACK_REQ, payload); // build the ACK-requesting frame
            final int timeoutMs = _ackTimeoutFor(opcode);                // per-try timeout for this opcode
            final String label = ProtocolOpcodes.opcodeName(opcode);    // human-readable opcode name for logs

            Log.v("DATA_S", "Sequenced send - seq: " + s + " opcode: " + label + " timeout: " + timeoutMs); // verbose log of the send

            final Pending p = new Pending(s, frame, label, timeoutMs, ACK_MAX_RETRIES, callback); // build the pending-ACK record
            p.timeout = () -> _onTimeout(s);                             // wire the timeout runnable
            pending.put(s, p);                                           // register as awaiting an ACK

            _transmit(frame);                                            // send the frame now
            ack.postDelayed(p.timeout, timeoutMs);                       // schedule the first-try timeout
            Main._LoadingBar(true);                                     // show the loading spinner
        });
    }

    /**
     * Fire-and-forget send for query/dump commands: no seq, no
     * retransmit, no ACK. Their streamed telemetry reply is the
     * confirmation, so they never raise a false "NO ACK" even when the
     * reply is large/slow.
     *
     * Called by: internal only - sendGetColor() (LED_GET_COLOR), the "get"
     * branch of sendDualColor() (LED_GET_DUAL_COLOR), sendSetting()'s "get
     * all" branch (SETTINGS_READ_ALL), sendWelcome()/sendWelcomeUdpDirect()
     * (HELLO), sendKeepAlive() (KEEPALIVE), sendDiffuserStatus()/
     * sendDiffuserHistory().
     *
     * @param opcode  Opcode to send.
     * @param payload Payload bytes, may be null.
     * @returns void — sends a fire-and-forget query/dump frame.
     */
    private void _sendBare(final byte opcode, final byte[] payload) { // sends a fire-and-forget query/dump frame
        Log.v("DATA_S", "Sending bare: " + ProtocolOpcodes.opcodeName(opcode)); // verbose log of the outgoing opcode
        if (!Main._TransportAvailable()) {                              // no transport can carry this command
            Log.i("DATA_ERR", "NOT AVAILABLE");                        // log the failure
            Log.v("DATA_S", "Transport not available for bare send");  // verbose log detail
            Main._Console(false, "--", "{#R}NOT AVAILABLE{##}");      // surface to the in-app console
            return;                                                     // nothing to send
        }
        _transmit(Frame.build(opcode, 0, 0, payload));                  // build and send an unsequenced frame
    }

    /**
     * Fires one datagram on a background thread using the shared socket
     * (Java DatagramSocket tolerates a concurrent send while DATAr
     * blocks in receive() on the same socket) — no more per-packet
     * ephemeral socket.
     *
     * Called by: internal only - _send() and _sendBare(). This is the one
     * place that picks the actual transport (local UDP vs MQTT).
     *
     * @param frame Exact bytes to put on the wire (already built).
     * @returns void — picks a transport and fires the frame.
     */
    private void _transmit(final byte[] frame) {                    // picks transport (UDP/MQTT) and fires the frame
        if (frame == null) {                                             // frame build failed
            Log.e("DATA_ERR", "Frame.build() returned null (payload too large?)"); // log the build failure
            return;                                                       // nothing to send
        }
        // Cloud path: no usable local UDP link -> publish over MQTT (HiveMQ).
        // Same frame bytes, so the ACK layer round-trips over the broker too.
        if (!Main._UDP_Available() && Main._MqttConnected()) {          // local UDP down but a cloud session is live
            Log.v("DATA_S", "MQTT : Transmitting " + frame.length + " bytes"); // verbose log of the cloud send
            Main._MqttPublish(frame);                                    // publish the same frame bytes over MQTT
            return;                                                       // done, cloud path taken
        }
        final DatagramSocket sock = socket;                              // snapshot the current socket reference
        if (sock == null || sock.isClosed()) {                          // no usable local socket
            Log.e("DATA_ERR", "UDP : NO SOCKET");                       // log the failure
            Log.v("DATA_S", "UDP : No socket available");               // verbose log detail
            return;                                                       // nothing to send
        }
        ioExecutor.execute(() -> {                                       // send off the main thread via the shared worker
            try {
                InetAddress address = InetAddress.getByName(ARDUINO_IP); // resolve the board's IP
                DatagramPacket dp = new DatagramPacket(frame, frame.length, address, ARDUINO_PORT); // build the outgoing packet
                sock.send(dp);                                            // send the packet
                Log.i("DATA_S", "UDP : SEND size [" + frame.length + "]"); // log the successful send
                Log.v("DATA_S", "UDP : Transmitted to " + ARDUINO_IP + ":" + ARDUINO_PORT); // verbose log of the destination
            } catch (Exception e) {                                       // send failed
                e.printStackTrace();                                       // print the stack trace for debugging
                Log.e("DATA_ERR", "UDP : Exception in _transmit: " + e.getMessage()); // log the failure
                Log.v("DATA_S", "UDP : Transmit exception: " + e.getMessage()); // verbose log detail
            }
        });
    }

    /**
     * Timeout for a pending command: retransmit while retries remain,
     * otherwise drop it and report NO ACK. Runs on the main looper.
     *
     * Called by: internal only - scheduled via ack.postDelayed() from
     * _send() (first arm) and from itself on each retry.
     *
     * @param s Sequence id whose timeout elapsed.
     * @returns void — retransmits or gives up as a side effect.
     */
    private void _onTimeout(int s) {                                // retransmits or gives up on a pending command
        final Pending p = pending.get(s);                                // this sequence's pending record, if any
        if (p == null) return;                       // already ACKed

        if (p.triesLeft > 0) {                                           // retries remain
            p.triesLeft--;                                                // consume one retry
            Log.i("DATA_S", "RETRY [" + p.label + "] left [" + p.triesLeft + "]"); // log the retry
            Log.v("DATA_S", "Retrying seq " + s + " tries left: " + p.triesLeft); // verbose log detail
            _transmit(p.frame);                                           // resend the same frame bytes
            ack.postDelayed(p.timeout, p.timeoutMs);                     // schedule the next timeout
        } else {                                                          // out of retries
            pending.remove(s);                                            // drop the pending record
            Main._LoadingBar(false);                                     // stop the loading spinner
            Main._Console(true, "◄◄", "{#R}NO ACK{##} [" + p.label + "]"); // report the failure to the console
            Log.i("DATA_S", "NO ACK [" + p.label + "]");                // log the failure
            Log.v("DATA_S", "No ACK for seq " + s + " after all retries"); // verbose log detail
        }
    }

    /**
     * Resolves a pending command from an incoming ACK frame. Called by
     * DATAr; re-posted to the ack looper so all pending-map access stays
     * on one thread.
     *
     * Called by: DataReceive._recvAck() - fed from an ACK frame, whether it
     * arrived over local UDP or (via DataReceive.onCloudMessage()) MQTT.
     *
     * @param s      Sequence id echoed by the controller.
     * @param result Result code (0 ok · 1 clamped · 2 rejected · 3 blocked ·
     *               4 locked · 5 unreachable · 6 unsupported ·
     *               7 unauthorized · 8 version mismatch).
     * @returns void — resolves the pending command and reports the result.
     */
    public void ackResolve(final int s, final int result) {        // resolves a pending command from an incoming ACK
        Log.v("DATA_S", "ACK resolve - seq: " + s + " result: " + result); // verbose log of the incoming ACK
        ack.post(() -> {                                                  // resolve on the main looper, alongside all pending-map access
            final Pending p = pending.remove(s);                          // remove and capture the matching pending record
            if (p == null) return;                   // unknown / duplicate ACK
            Log.v("DATA_S", "ACK resolved for seq " + s);                // verbose log of the resolution
            ack.removeCallbacks(p.timeout);                               // cancel the scheduled timeout
            Main._LoadingBarResult(_colorForResult(result));             // stop the spinner, tinted by result
            _reportResult(p.label, result);                               // log a non-trivial result to the console
            if (p.callback != null) p.callback.onResult(result);        // notify the caller's optional callback
        });
    }

    /**
     * Surfaces a non-trivial result to the console. Code 0 (ok) is
     * silent on screen – the spinner's own color is already the
     * positive confirmation.
     *
     * Called by: internal only - ackResolve().
     *
     * @param label  Opcode name.
     * @param result Result code from the controller.
     * @returns void — logs the result to the console as a side effect.
     */
    private void _reportResult(String label, int result) {         // logs a non-trivial ACK result to console
        Log.v("DATA_S", "Reporting result for: " + label + " result: " + result); // verbose log of the result
        String tag;                                                       // display tag for this result code
        switch (result) {                                                 // map result code to a display tag
            case 0:  Log.i("DATA_R", "ACK OK [" + label + "]"); return;
            case 1:  tag = "{#Y}CLAMPED{##}";            break;
            case 2:  tag = "{#R}REJECTED{##}";           break;
            case 3:  tag = "{#R}BLOCKED{##}";            break;
            case 4:  tag = "{#Y}LOCKED{##}";             break;
            case 5:  tag = "{#R}UNREACHABLE / NO WATER{##}"; break;
            case 7:  tag = "{#R}UNAUTHORIZED{##}";       break;
            case 8:  tag = "{#R}VERSION MISMATCH{##}";   break;
            default: tag = "{#R}UNSUPPORTED{##}";        break;
        }
        Log.i("DATA_R", "ACK [" + result + "] [" + label + "]");        // log the raw result code
        Main._Console(true, "◄◄", tag + " [" + label + "]");           // surface the tagged result to the console
    }

    /**
     * Resolves the loading-bar tint for an ACK result, reusing the app's
     * existing status_* semantic palette so the color means the same
     * thing here as it does everywhere else in the UI.
     *
     * Called by: internal only - ackResolve().
     *
     * @param result Result code from the controller.
     * @returns The theme-resolved color for the loading bar.
     */
    private int _colorForResult(int result) {                      // resolves loading-bar tint for an ACK result
        int colorRes;                                                     // color resource matching this result
        switch (result) {                                                 // map result code to a semantic color
            case 0:  colorRes = R.color.status_on_green;      break; // ok
            case 1:  colorRes = R.color.status_ready_yellow;  break; // clamped
            case 3:  colorRes = R.color.status_autooff_grey;  break; // blocked - no active source
            case 4:  colorRes = R.color.status_parfum_violet; break; // locked - parfum busy
            case 5:  colorRes = R.color.status_no_water_blue; break; // unreachable / no water
            default: colorRes = R.color.status_off_red;       break; // 2 rejected · 6 unsupported · 7 unauthorized · 8 version mismatch
        }
        return ThemeManager.getColor(Main, colorRes);                    // resolve the theme-adjusted color
    }

    // ========================================================
    //  Public send methods
    //  Each method builds the binary opcode + payload, calls _send(),
    //  and logs the action to Logcat. Names/signatures unchanged from the
    //  original ASCII-era API - see this file's header comment.
    // ========================================================

    // --------------------------------------------------------
    // Test / Debug
    // --------------------------------------------------------
    /**
     * Sends a test-mode command. Opcode: SET_TEST_MODE, payload=[mode].
     *
     * Called by: SettingsManager (TestMode picker callbacks), via the
     * TestModePopup UI.
     *
     * @param mode Test mode index (0 = NONE, 1 = TV ON, ...). See SET_TestMode[] in SET (SettingsManager).
     * @returns void — sends the command as a side effect.
     */
    public void sendTestMode(int mode) {                            // sends a test-mode command
        Log.v("DATA_S", "Sending test mode: " + mode);                  // verbose log of the request
        _send(ProtocolOpcodes.Opcode.SET_TEST_MODE, new byte[]{ (byte) mode }); // build and send the frame
        Log.i("DATA_S", "TEST MODE [" + mode + "]");                    // log the sent mode
    }

    /**
     * Sends a one-shot diffuser test action. Opcode: SET_TEST_DIFFUSER,
     * payload=[val] where val = 00 off · 01-04 mode · FF random color.
     *
     * Called by: SettingsManager (TestMode picker, DIFFUSER slot).
     *
     * @param val Diffuser test value (0-255).
     * @returns void — sends the command as a side effect.
     */
    public void sendTestDiffuser(int val) {                        // sends a one-shot diffuser test action
        Log.v("DATA_S", "Sending test diffuser: " + val);               // verbose log of the request
        _send(ProtocolOpcodes.Opcode.SET_TEST_DIFFUSER, new byte[]{ (byte) val }); // build and send the frame
        Log.i("DATA_S", "TEST DIFFUSER [" + val + "]");                 // log the sent value
    }

    // --------------------------------------------------------
    // Diffuser parfum mode
    // --------------------------------------------------------
    /**
     * Starts the diffuser's Parfum mode - a timed "insist" run during
     * which the diffuser ignores every stop/reconfigure command until
     * the window expires, dispensing in the chosen pattern. Opcode:
     * DIFFUSER_PARFUM_START, payload = minutes(u16) + mode(u8).
     *
     * Called by: StatusManager, via the ParfumPopup UI's "start" callback.
     *
     * @param minutes Duration in minutes, clamped to 1-360.
     * @param mode    Index into PARFUM_MODES, clamped to 0..PARFUM_MODES.length-1.
     * @returns void — sends the command as a side effect.
     */
    public void sendParfum(int minutes, int mode) {                // starts diffuser Parfum mode for N minutes
        Log.v("DATA_S", "Sending parfum - minutes: " + minutes + " mode: " + mode); // verbose log of the request
        if (minutes < 1)   minutes = 1;                                  // clamp to the minimum
        if (minutes > 360) minutes = 360;                                 // clamp to the maximum
        mode = Math.max(0, Math.min(PARFUM_MODES.length - 1, mode));    // clamp mode index into range
        int wireVal = PARFUM_MODE_VALUES[mode];                          // resolve this mode's wire value
        ProtocolOpcodes.DiffuserParfumStartPayload p = new ProtocolOpcodes.DiffuserParfumStartPayload(); // build the payload struct
        p.minutes = minutes; p.mode = wireVal;                           // populate minutes and mode fields
        _send(ProtocolOpcodes.Opcode.DIFFUSER_PARFUM_START, p.pack()); // pack and send the frame
        Log.i("DATA_S", "PARFUM ON [" + minutes + " min] MODE [" + PARFUM_MODES[mode] + "]"); // log the sent request
    }

    /**
     * Cancels the diffuser's Parfum mode and shuts the diffuser down.
     * Opcode: DIFFUSER_PARFUM_CANCEL, no payload.
     *
     * Called by: StatusManager, via the ParfumPopup UI's "stop" callback.
     *
     * @returns void — sends the command as a side effect.
     */
    public void sendParfumOff() {                                  // cancels diffuser Parfum mode
        Log.v("DATA_S", "Sending parfum off");                          // verbose log of the request
        _send(ProtocolOpcodes.Opcode.DIFFUSER_PARFUM_CANCEL, null);    // send the cancel frame
        Log.i("DATA_S", "PARFUM OFF");                                  // log the sent request
    }

    /**
     * Shuts the diffuser down and locks it against any further mode-changing
     * command (turn-on, parfum start - from this app, SmartTV's own auto-on,
     * or anywhere else) until a plain DIFFUSER_SHUTDOWN is received, which
     * resets the lock. Opcode: DIFFUSER_FORCE_SHUTDOWN, no payload.
     *
     * Called by: StatusManager, via DiffuserUsagePopup's "Force shutdown" button.
     *
     * @returns void — sends the command as a side effect.
     */
    public void sendDiffuserForceShutdown() {                      // shuts the diffuser down and locks it for this session
        Log.v("DATA_S", "Sending diffuser force-shutdown");             // verbose log of the request
        _send(ProtocolOpcodes.Opcode.DIFFUSER_FORCE_SHUTDOWN, null);  // send the force-shutdown frame
        Log.i("DATA_S", "DIFFUSER FORCE SHUTDOWN");                     // log the sent request
    }

    /**
     * Forces a lux level on the Arduino (held for the test-mode
     * duration, then the light sensor takes over again). Uses the
     * extended ACK window (EXT_ACK_TIMEOUT_MS) - see
     * _needsExtendedAckWindow(). Opcode: SET_TEST_LUX, payload=[level].
     *
     * Called by: SettingsManager (TestMode picker, lux slot).
     *
     * @param level Lux level (1..4).
     * @returns void — sends the command as a side effect.
     */
    public void sendTestLux(int level) {                            // forces a test lux level
        Log.v("DATA_S", "Sending test lux: " + level);                  // verbose log of the request
        _send(ProtocolOpcodes.Opcode.SET_TEST_LUX, new byte[]{ (byte) level }); // build and send the frame
        Log.i("DATA_S", "TEST LUX [" + level + "]");                    // log the sent level
    }

    /**
     * Requests a diagnostic dump for one category. Opcode: DIAG_HEALTH,
     * payload=[category]. Replaces the old per-module ASCII debug dump
     * ('K' + index) with a real dump per firmware module - see
     * SettingsManager.SET_Debug and Diag.h's DIAG::Category enum for the
     * matching list (both must stay index-parallel, 16 entries: HEALTH +
     * one per DBG::Module).
     *
     * Called by: MainActivity (pinned HEALTH row + tabbed debug grid).
     *
     * @param category Index into SettingsManager.SET_Debug - must match
     *                 Diag.h's DIAG::Category enum order exactly.
     * @returns void — sends the request as a side effect.
     */
    public void sendDebug(int category) {                           // requests a diagnostic dump for one category
        Log.v("DATA_S", "Sending diag category " + category);          // verbose log of the request
        ProtocolOpcodes.DiagHealthPayload p = new ProtocolOpcodes.DiagHealthPayload(); // build the payload struct
        p.category = category;                                          // populate the category field
        _sendBare(ProtocolOpcodes.Opcode.DIAG_HEALTH, p.pack());       // pack and send the frame, fire-and-forget
        Log.i("DATA_S", "[DIAG_HEALTH] # DEBUG category [" + category + "]"); // log the sent category
    }

    // --------------------------------------------------------
    // Welcome / handshake
    // --------------------------------------------------------
    /**
     * Sends the welcome / handshake packet so the Arduino knows the app
     * is alive. Opcode: HELLO, payload=[proto_version=1].
     *
     * Called by: MainActivity (init handshake, and again from onResume() on
     * every resume/reconnect) and MqttTransport (re-announce over cloud
     * after a fresh broker connect, when local UDP isn't the active link).
     *
     * @param caller Identifies the calling context, for logging only.
     * @returns void — sends the handshake as a side effect.
     */
    public void sendWelcome(String caller) {                       // sends the HELLO handshake packet
        Log.v("DATA_S", "Sending welcome from: " + caller);            // verbose log of the caller
        _sendBare(ProtocolOpcodes.Opcode.HELLO, new byte[]{ 1 });     // send the handshake, fire-and-forget
        Log.i("DATA_S", "[HELLO] # WELCOME (" + caller + ")");        // log the sent handshake
    }

    /**
     * Sends the welcome straight over the local UDP socket, bypassing
     * the cloud router in _transmit(). Used by the transport supervisor
     * to PROBE whether the board is reachable on the LAN while the app
     * is on cloud: if it answers, the reply lands on the UDP socket and
     * promotes the link back to local. Harmless no-op if the board isn't
     * on the LAN. Never routed to MQTT, so it can never be mistaken for
     * a cloud welcome.
     *
     * Called by: MainActivity - _connectTransport() (first probe on WiFi)
     * and _superviseTransport() (repeated LAN probe while parked on cloud).
     *
     * @returns void — sends the probe as a side effect.
     */
    public void sendWelcomeUdpDirect() {                            // sends HELLO straight over local UDP, bypassing cloud
        Log.v("DATA_S", "UDP : Sending welcome direct probe");         // verbose log of the probe
        _transmitUdpDirect(Frame.build(ProtocolOpcodes.Opcode.HELLO, 0, 0, new byte[]{ 1 })); // build and send the probe frame
        Log.i("DATA_S", "UDP : [HELLO] # WELCOME (udp-probe)");        // log the sent probe
    }

    /**
     * Fires one datagram over the shared socket unconditionally (no
     * cloud routing, no availability guard). Backs
     * sendWelcomeUdpDirect().
     *
     * Called by: internal only - sendWelcomeUdpDirect().
     *
     * @param frame Exact bytes to put on the wire.
     * @returns void — fires one datagram unconditionally.
     */
    private void _transmitUdpDirect(final byte[] frame) {          // fires one datagram unconditionally over local socket
        Log.v("DATA_S", "UDP : Transmitting direct, " + (frame == null ? 0 : frame.length) + " bytes"); // verbose log of the send
        if (frame == null) return;                                       // nothing to send
        final DatagramSocket sock = socket;                              // snapshot the current socket reference
        if (sock == null || sock.isClosed()) {                          // no usable local socket
            Log.v("DATA_S", "UDP : Socket not available for direct send"); // verbose log detail
            return;                                                       // nothing to send
        }
        ioExecutor.execute(() -> {                                       // send off the main thread via the shared worker
            try {
                InetAddress address = InetAddress.getByName(ARDUINO_IP); // resolve the board's IP
                sock.send(new DatagramPacket(frame, frame.length, address, ARDUINO_PORT)); // send the packet directly
                Log.v("DATA_S", "UDP : direct sent to " + ARDUINO_IP + ":" + ARDUINO_PORT); // verbose log of the destination
            } catch (Exception e) {                                       // send failed
                Log.e("DATA_ERR", "UDP : Exception in _transmitUdpDirect: " + e.getMessage()); // log the failure
                Log.v("DATA_S", "UDP : direct exception: " + e.getMessage()); // verbose log detail
            }
        });
    }

    /**
     * Answers the board's keep-alive ping. Opcode: KEEPALIVE, bare (no
     * ack - the board treats it as liveness only). Cloud-aware via
     * _transmit, so it round-trips over MQTT when the local UDP link is
     * down.
     *
     * Called by: DataReceive._recvKeepAlive(), answering the board's
     * KEEPALIVE ping (whichever transport it arrived on).
     *
     * @returns void — sends the reply as a side effect.
     */
    public void sendKeepAlive() {                                   // answers the board's keep-alive ping
        Log.v("DATA_S", "Sending keep-alive");                          // verbose log of the reply
        _sendBare(ProtocolOpcodes.Opcode.KEEPALIVE, null);             // send the bare keep-alive reply
    }

    /**
     * Asks the diffuser for its current status. Opcode:
     * DIFFUSER_STATUS_QUERY, payload=[verbose=0]. Sent when the Parfum
     * popup opens so the board answers with the live parfum minutes
     * (TELEM_PARFUM_REMAINING) if a window is running.
     *
     * Called by: StatusManager, when the Parfum popup opens.
     *
     * @returns void — sends the request as a side effect.
     */
    public void sendDiffuserStatus() {                              // requests current diffuser status
        Log.v("DATA_S", "Sending diffuser status request");            // verbose log of the request
        _sendBare(ProtocolOpcodes.Opcode.DIFFUSER_STATUS_QUERY, new byte[]{ 0 }); // send the status query, fire-and-forget
        Log.i("DATA_S", "[DIFFUSER_STATUS_QUERY] # DIFFUSER STATUS REQUEST"); // log the sent request
    }

    /**
     * Asks for the diffuser's full refill-cycle history. Opcode:
     * DIFFUSER_HISTORY_QUERY - on demand only, unlike
     * sendDiffuserStatus() (which rides the periodic poll). SmartTV
     * relays the diffuser's reply straight through without caching it,
     * so call this whenever the history is actually needed (e.g.
     * opening a history view) rather than polling it continuously.
     *
     * Called by: MainActivity, when the diffuser history view is opened.
     *
     * @returns void — sends the request as a side effect.
     */
    public void sendDiffuserHistory() {                             // requests full diffuser refill-cycle history
        Log.v("DATA_S", "Sending diffuser history request");           // verbose log of the request
        _sendBare(ProtocolOpcodes.Opcode.DIFFUSER_HISTORY_QUERY, null); // send the history query, fire-and-forget
        Log.i("DATA_S", "[DIFFUSER_HISTORY_QUERY] # DIFFUSER HISTORY REQUEST"); // log the sent request
    }

    /**
     * Tells the diffuser a manual refill just happened. Opcode:
     * DIFFUSER_MANUAL_REFILL - e.g. the user topped it off before it ran
     * dry. The diffuser banks the current usage cycle into its refill
     * history, resets the usage accumulator to 0, and clears any
     * out-of-water alert, then replies with a normal status push
     * reflecting the fresh state.
     *
     * Called by: DiffuserUsagePopup, on the manual-refill button.
     *
     * @returns void — sends the notification as a side effect.
     */
    public void sendDiffuserManualRefill() {                       // tells diffuser a manual refill happened
        Log.v("DATA_S", "Sending diffuser manual refill");             // verbose log of the request
        _send(ProtocolOpcodes.Opcode.DIFFUSER_MANUAL_REFILL, null);    // send the ACKed manual-refill command
        Log.i("DATA_S", "[DIFFUSER_MANUAL_REFILL] # DIFFUSER MANUAL REFILL"); // log the sent request
    }

    // --------------------------------------------------------
    // LED colour & selection
    // --------------------------------------------------------
    /**
     * Requests the current LED colours from the Arduino. Opcode:
     * LED_GET_COLOR - Arduino replies with TELEM_COLOR_SYNC.
     *
     * Called by: MainActivity._ResyncDeviceState() (after a reconnect) and
     * page-navigation refreshes.
     *
     * @returns void — sends the request as a side effect.
     */
    public void sendGetColor() {                                    // requests current LED colors from Arduino
        Log.v("DATA_S", "Sending get color request");                  // verbose log of the request
        _sendBare(ProtocolOpcodes.Opcode.LED_GET_COLOR, null);        // send the color query, fire-and-forget
        Log.i("DATA_S", "[LED_GET_COLOR] # GET COLOR");                // log the sent request
    }

    /**
     * Sets a solid colour for currently selected LEDs. Opcode:
     * LED_SET_COLOR, payload=[r,g,b].
     *
     * Called by: LEDManager (colour picker / swatch taps), typically paired
     * with a preceding sendSelectLed().
     *
     * @param r Red channel 0-255.
     * @param g Green channel 0-255.
     * @param b Blue channel 0-255.
     * @returns void — sends the command as a side effect.
     */
    public void sendColor(int r, int g, int b) {                   // sets solid color for selected LEDs
        Log.v("DATA_S", "Sending color - R:" + r + " G:" + g + " B:" + b); // verbose log of the request
        _send(ProtocolOpcodes.Opcode.LED_SET_COLOR, new byte[]{ (byte) r, (byte) g, (byte) b }); // build and send the frame
        Log.i("DATA_S", "[LED_SET_COLOR] # COLOR [" + r + " " + g + " " + b + "]"); // log the sent color
    }

    /**
     * Sends or requests dual-colour (left/right split).
     *
     * When ALL six parameters are -1 the Arduino is asked to return the
     * current dual colour (opcode: LED_GET_DUAL_COLOR). Otherwise a new
     * dual colour is set (opcode: LED_SET_DUAL_COLOR, shake=0).
     *
     * Called by: LEDManager (dual-colour swatch row and the RgbChannelPopup
     * "set" callback), and MainActivity._ResyncDeviceState() (GET form,
     * after a reconnect).
     *
     * @param r1 Left Red (-1 to request current value).
     * @param g1 Left Green (-1 to request current value).
     * @param b1 Left Blue (-1 to request current value).
     * @param r2 Right Red (-1 to request current value).
     * @param g2 Right Green (-1 to request current value).
     * @param b2 Right Blue (-1 to request current value).
     * @returns void — sends or requests the dual color as a side effect.
     */
    public void sendDualColor(int r1, int g1, int b1, int r2, int g2, int b2) { // sends or requests dual (left/right) colors
        if (r1 == -1 && g1 == -1 && b1 == -1 && r2 == -1 && g2 == -1 && b2 == -1) { // all sentinel: request the current value
            Log.v("DATA_S", "Sending get dual color request");            // verbose log of the request
            _sendBare(ProtocolOpcodes.Opcode.LED_GET_DUAL_COLOR, null);  // send the get-dual-color query, fire-and-forget
            Log.i("DATA_S", "[LED_GET_DUAL_COLOR] # GET DUAL COLOR");    // log the sent request
        } else {                                                          // real values: set a new dual color
            Log.v("DATA_S", "Sending dual color - L:" + r1 + "," + g1 + "," + b1 + " R:" + r2 + "," + g2 + "," + b2); // verbose log of the request
            ProtocolOpcodes.LedSetDualColorPayload p = new ProtocolOpcodes.LedSetDualColorPayload(); // build the payload struct
            p.shake = 0; p.r1 = r1; p.g1 = g1; p.b1 = b1; p.r2 = r2; p.g2 = g2; p.b2 = b2; // populate all fields, shake off
            _send(ProtocolOpcodes.Opcode.LED_SET_DUAL_COLOR, p.pack()); // pack and send the frame
            Log.i("DATA_S", "[LED_SET_DUAL_COLOR] # DUAL COLOR ["
                    + r1 + " " + g1 + " " + b1 + "] <> ["
                    + r2 + " " + g2 + " " + b2 + "]");                    // log the sent colors
        }
    }

    /**
     * Sends a shake-triggered dual colour. Opcode: LED_SET_DUAL_COLOR,
     * shake=1.
     *
     * Called by: MainActivity's shake-sensor handler.
     *
     * @param r1 Left Red 0-255.
     * @param g1 Left Green 0-255.
     * @param b1 Left Blue 0-255.
     * @param r2 Right Red 0-255.
     * @param g2 Right Green 0-255.
     * @param b2 Right Blue 0-255.
     * @returns void — sends the command as a side effect.
     */
    public void sendShakeDualColor(int r1, int g1, int b1, int r2, int g2, int b2) { // sends a shake-triggered dual color
        Log.v("DATA_S", "Sending shake dual color - L:" + r1 + "," + g1 + "," + b1 + " R:" + r2 + "," + g2 + "," + b2); // verbose log of the request
        ProtocolOpcodes.LedSetDualColorPayload p = new ProtocolOpcodes.LedSetDualColorPayload(); // build the payload struct
        p.shake = 1; p.r1 = r1; p.g1 = g1; p.b1 = b1; p.r2 = r2; p.g2 = g2; p.b2 = b2; // populate all fields, shake on
        _send(ProtocolOpcodes.Opcode.LED_SET_DUAL_COLOR, p.pack());    // pack and send the frame
        Log.i("DATA_S", "[LED_SET_DUAL_COLOR shake] # SHAKE DUAL COLOR ["
                + r1 + " " + g1 + " " + b1 + "] <> ["
                + r2 + " " + g2 + " " + b2 + "]");                        // log the sent colors
    }

    /**
     * Sets LED brightness for currently selected LEDs. Opcode:
     * LED_SET_BRIGHTNESS, payload=[brightness].
     *
     * Called by: LEDManager (brightness slider).
     *
     * @param brightness 0-255 (capped by Arduino to LED_MAX_BAR_BRIGHTNESS).
     * @returns void — sends the command as a side effect.
     */
    public void sendBrightness(int brightness) {                   // sets brightness for selected LEDs
        Log.v("DATA_S", "Sending brightness: " + brightness);          // verbose log of the request
        _send(ProtocolOpcodes.Opcode.LED_SET_BRIGHTNESS, new byte[]{ (byte) brightness }); // build and send the frame
        Log.i("DATA_S", "[LED_SET_BRIGHTNESS] # BRIGHTNESS [" + brightness + "]"); // log the sent brightness
    }

    /**
     * Sends the LED selection bitmask to the Arduino. Opcode:
     * LED_SET_SELECTION, payload = 8-byte bitmask (bit i of byte i/8 =
     * LED i selected) - packed from the flat boolean[] the UI keeps.
     *
     * Called by: LEDManager (every selection change) and
     * MainActivity._ResyncDeviceState() (re-push after a reconnect, since
     * "selected" is app-local and the Arduino can't re-derive it).
     *
     * @param ledSelected boolean[] from LED (LEDManager). Length must equal LED_TOTAL.
     * @param ledTotal    Total number of LEDs (LED.LED_TOTAL).
     * @returns void — sends the command as a side effect.
     */
    public void sendSelectLed(boolean[] ledSelected, int ledTotal) { // sends LED selection bitmask
        Log.v("DATA_S", "Sending LED selection for " + ledTotal + " LEDs"); // verbose log of the request
        byte[] mask = new byte[8];                                       // 8-byte bitmask, one bit per LED
        StringBuilder logMsg = new StringBuilder("[ ");                 // human-readable selection summary for the log
        for (int i = 0; i < ledTotal && i < 64; i++) {                  // walk every LED, capped at 64 (8 bytes worth)
            if (ledSelected[i]) mask[i / 8] |= (byte) (1 << (i % 8));   // set this LED's bit if selected
            logMsg.append("(").append(i)
                  .append(ledSelected[i] ? "•" : "◯").append(") ");    // append this LED's selected/unselected glyph
        }
        logMsg.append("] # SELECT LED");                                 // finish the log summary
        Log.i("DATA_S", logMsg.toString());                              // log the full selection summary
        ProtocolOpcodes.LedSetSelectionPayload p = new ProtocolOpcodes.LedSetSelectionPayload(); // build the payload struct
        p.mask = mask;                                                    // populate the bitmask field
        _send(ProtocolOpcodes.Opcode.LED_SET_SELECTION, p.pack());     // pack and send the frame
    }

    // --------------------------------------------------------
    // Settings
    // --------------------------------------------------------
    /**
     * Sends a settings command to the Arduino.
     *
     *   setting == -1        → request all settings (opcode: SETTINGS_READ_ALL)
     *   setting == SET_TOTAL → send all default values (opcode: SETTINGS_WRITE,
     *                          one frame carrying every {id,val} pair)
     *   otherwise            → send one setting (opcode: SETTINGS_WRITE, one pair)
     *
     * Called by: SettingsManager (slider/switch changes and "reset to
     * defaults") and MainActivity._ResyncDeviceState() (GET form, after a
     * reconnect).
     *
     * @param setting  Setting id, or -1 (get all), or SET_TOTAL (defaults).
     *                 This is the Arduino EEPROM id (SettingInfo.id()),
     *                 NOT a position in setInfo - the list can be in any
     *                 order, lookups below always match by id.
     * @param setInfo  List of SettingInfo objects from SET (SettingsManager).
     * @param setTotal SET_TOTAL constant from SET (SettingsManager).
     * @returns void — sends the command(s) as a side effect.
     */
    public void sendSetting(int setting,
                            java.util.List<SettingInfo> setInfo,
                            int setTotal) {                            // sends one/all/default settings values
        Log.v("DATA_S", "Sending setting - id: " + setting);            // verbose log of the request
        if (setting == -1) {                                             // requesting the full settings dump
            Log.v("DATA_S", "Requesting all settings");                  // verbose log detail
            Log.i("DATA_S", "[SETTINGS_READ_ALL] # GET SETTINGS INFO"); // log the sent request
            _sendBare(ProtocolOpcodes.Opcode.SETTINGS_READ_ALL, null); // send the read-all query, fire-and-forget

        } else if (setting == setTotal) {                                // resetting every setting to its default
            // Send all default values in one SETTINGS_WRITE frame - "N x
            // {id(u8),val(u8)}" is the raw/variable layout protocol_table.json
            // documents for this opcode.
            Log.v("DATA_S", "Sending all default settings");             // verbose log detail
            byte[] payload = new byte[setInfo.size() * 2];               // one {id,val} pair per setting
            StringBuilder logMsg = new StringBuilder("[");               // human-readable summary for the log
            int i = 0;                                                    // write cursor into the payload array
            for (SettingInfo si : setInfo) {                              // walk every setting
                payload[i++] = (byte) si.id();                            // write this setting's id
                payload[i++] = (byte) si.defaultValue();                  // write this setting's default value
                logMsg.append(String.format("(%d:%d)", si.id(), si.defaultValue())); // append to the log summary
            }
            logMsg.append("] # SETTINGS");                                // finish the log summary
            Log.i("DATA_S", logMsg.toString());                          // log the full defaults being sent
            _send(ProtocolOpcodes.Opcode.SETTINGS_WRITE, payload);      // send the bulk-write frame

        } else {                                                          // sending one specific setting
            // Send one setting - find it by id (not list position), since
            // not every setting is backed by a BubbleSeekBar anymore (some
            // are switches or selectable steppers) and id never equals
            // list position once settings get reordered on screen.
            SettingInfo target = null;                                   // the matched setting, if found
            for (SettingInfo si : setInfo) {                              // walk every setting looking for the requested id
                if (si.id() == setting) { target = si; break; }          // found it, stop searching
            }
            if (target == null) {                                        // no setting registered for this id
                Log.i("DATA_S", "[SETTING id " + setting + "] NOT FOUND - not sent"); // log the failure
                return;                                                    // nothing to send
            }
            int progress = target.currentValue();                        // this setting's current value to send
            Log.v("DATA_S", "Setting " + setting + " value: " + progress); // verbose log of the value
            _send(ProtocolOpcodes.Opcode.SETTINGS_WRITE, new byte[]{ (byte) setting, (byte) progress }); // send the single {id,val} pair
            Log.i("DATA_S", "[SETTINGS_WRITE] # SETTING [" + setting + " " + progress + "]"); // log the sent setting
        }
    }

    // --------------------------------------------------------
    // Ambient / Enable-Disable
    // --------------------------------------------------------
    /**
     * Enables or disables ambient mode on the Arduino. Opcode:
     * SET_AMBIENT_MODE, payload=[1] (on) or [0] (off).
     *
     * Called by: StatusManager (ambient icon tap).
     *
     * @param mode True = ON, false = OFF.
     * @returns void — sends the command as a side effect.
     */
    public void sendAmbientMode(boolean mode) {                    // enables or disables ambient mode
        Log.v("DATA_S", "Sending ambient mode: " + mode);              // verbose log of the request
        _send(ProtocolOpcodes.Opcode.SET_AMBIENT_MODE, new byte[]{ (byte) (mode ? 1 : 0) }); // build and send the frame
        Log.i("DATA_S", "[SET_AMBIENT_MODE] # AMBIENT MODE [" + mode + "]"); // log the sent mode
    }

    /**
     * Toggles LED strip enable/disable. Opcode: LED_SET_ENABLE, no
     * payload (Arduino toggles its internal state).
     *
     * Called by: SettingsManager (LED enable/disable switch).
     *
     * @param stsEnableDisable Current enable/disable status from STS. Used
     *                         only for logging – the Arduino toggles itself.
     * @returns void — sends the command as a side effect.
     */
    public void sendEnableDisable(StatusManager.STS_EnableDisable stsEnableDisable) { // toggles LED strip enable/disable
        Log.v("DATA_S", "Sending enable/disable: " + stsEnableDisable); // verbose log of the current state
        _send(ProtocolOpcodes.Opcode.LED_SET_ENABLE, null);            // send the toggle command
        Log.i("DATA_S", "[LED_SET_ENABLE] # LED "
                + (stsEnableDisable == StatusManager.STS_EnableDisable.ON
                   ? "DISABLE" : "ENABLE"));                              // log the resulting action (opposite of current state)
    }

    // --------------------------------------------------------
    // Remote Telnet (new capability - not present in the ASCII-era protocol)
    // --------------------------------------------------------
    /**
     * Remotely enables or disables the SmartTV's own Telnet server.
     * Opcode: SET_TELNET_ENABLE, payload=[1]/[0]. Flashed OFF, no
     * EEPROM persistence on the firmware side - never survives a
     * reboot/reflash unattended (01_PROTOCOL.md / 00_PLAN.md SS9 R1).
     *
     * Called by: MainActivity's new Telnet toggle button (debug/settings area).
     *
     * @param on True = enable, false = disable.
     * @returns void — sends the command as a side effect.
     */
    public void sendTelnetEnable(boolean on) {                     // remotely toggles SmartTV's telnet server
        Log.v("DATA_S", "Sending telnet enable: " + on);               // verbose log of the request
        _send(ProtocolOpcodes.Opcode.SET_TELNET_ENABLE, new byte[]{ (byte) (on ? 1 : 0) }); // build and send the frame
        Log.i("DATA_S", "[SET_TELNET_ENABLE] # TELNET [" + on + "]"); // log the sent state
    }

    /**
     * Opcode: SET_POWER_TEST, measuring only - the app never asks for the
     * maximum load. Sent without an ACK, the readings are the answer, and it
     * repeats every 2 s, so a failure must not fill the console.
     *
     * Called by: SupplyGraphPopup, on open/renew/close.
     *
     * @param mode 0 = end, 1 = start measuring every 0.5 s, 3 = keep it going.
     * @returns void — sends the command as a side effect.
     */
    public void sendPowerTest(int mode) {                           // starts/renews/ends the 0.5 s supply readings
        if (!Main._TransportAvailable()) return;                        // no link, the popup shows it
        ProtocolOpcodes.SetPowerTestPayload p = new ProtocolOpcodes.SetPowerTestPayload(); // limits stay 0, only used for the maximum load
        p.mode = mode;                                                  // what to do
        _sendBare(ProtocolOpcodes.Opcode.SET_POWER_TEST, p.pack());     // build and send the frame
    }

    /**
     * Opcode: SET_LIVE_MONITOR, payload=[1]/[0]. Arms/re-arms (on=true)
     * or disarms (on=false) the DBG > REALTIME popup's live-monitor
     * stream (TELEM_LIVE_MONITOR, ~200ms cadence, see DataReceive) - the
     * board auto-disarms on its own ~5s after the last arm/re-arm if
     * nothing resends this, so the popup must call this again
     * periodically (well under 5s) for as long as it stays open, and
     * once more with on=false right before it closes.
     *
     * Called by: the DBG > REALTIME popup, on open/re-arm/close.
     *
     * @param on True = arm/re-arm, false = disarm immediately.
     * @returns void — sends the command as a side effect.
     */
    public void sendLiveMonitor(boolean on) {                       // arms/re-arms or disarms the live-monitor stream
        Log.v("DATA_S", "Sending live monitor: " + on);                // verbose log of the request
        _send(ProtocolOpcodes.Opcode.SET_LIVE_MONITOR, new byte[]{ (byte) (on ? 1 : 0) }); // build and send the frame
        Log.i("DATA_S", "[SET_LIVE_MONITOR] # " + (on ? "arm" : "disarm")); // log the sent state
    }

    // --------------------------------------------------------
    // Runtime debug/verbose flags (DebugConfig.h on the SmartTV)
    // --------------------------------------------------------
    /**
     * Toggles one module's runtime normal/verbose debug tier on the
     * SmartTV. Opcode: SET_DEBUG_FLAGS, payload=[module, normal,
     * verbose]. Not persisted - resets to all-off on reboot, same as
     * SET_TELNET_ENABLE. The board replies with a fresh
     * TELEM_DEBUG_FLAGS (see DataReceive) so the UI stays in sync even
     * if the ACK is dropped.
     *
     * Called by: MainActivity's debug-flags popup.
     *
     * @param module  SettingsManager.SET_DebugFlagModule index (0=NET..14=TASK,
     *                matches AppLink.cpp/DebugConfig.h's DBG::Module enum).
     * @param normal  normal-tier DLOG_x() on/off.
     * @param verbose verbose-tier DLOGV_x() on/off.
     * @returns void — sends the command as a side effect.
     */
    public void sendDebugFlags(int module, boolean normal, boolean verbose) { // toggles one module's runtime debug tier
        Log.v("DATA_S", "Sending debug flags - module: " + module + " normal: " + normal + " verbose: " + verbose); // verbose log of the request
        ProtocolOpcodes.SetDebugFlagsPayload p = new ProtocolOpcodes.SetDebugFlagsPayload(); // build the payload struct
        p.module = module;                                               // populate the module field
        p.normal = normal ? 1 : 0;                                       // populate the normal-tier flag
        p.verbose = verbose ? 1 : 0;                                     // populate the verbose-tier flag
        _send(ProtocolOpcodes.Opcode.SET_DEBUG_FLAGS, p.pack());       // pack and send the frame
        Log.i("DATA_S", "[SET_DEBUG_FLAGS] # module [" + module + "] normal [" + normal + "] verbose [" + verbose + "]"); // log the sent flags
    }

    /**
     * Requests a fresh TELEM_DEBUG_FLAGS push - used to sync the
     * debug-flags popup to the board's actual current state on open,
     * since the flags aren't otherwise part of the HELLO burst.
     *
     * Called by: MainActivity's debug-flags popup, on show.
     *
     * @returns void — sends the request as a side effect.
     */
    public void sendDebugFlagsQuery() {                             // requests fresh debug-flags state
        Log.v("DATA_S", "Sending debug flags query");                   // verbose log of the request
        _sendBare(ProtocolOpcodes.Opcode.DEBUG_FLAGS_QUERY, null);     // send the query, fire-and-forget
        Log.i("DATA_S", "[DEBUG_FLAGS_QUERY] # requested");            // log the sent request
    }

    // --------------------------------------------------------
    // MQTT credential provisioning
    // --------------------------------------------------------
    /**
     * Provisions (or forces re-verify) the MQTT broker credentials
     * cached on the controller. Opcode: SET_MQTT_CREDENTIALS, payload =
     * userLen(u8)+user+passLen(u8)+pass - raw UTF-8 bytes, no base64 (v1
     * frames aren't ASCII-constrained, unlike the old "$&lt;b64u&gt;,&lt;b64p&gt;"
     * scheme). The controller does NOT trust this pair blindly: it
     * live-verifies it with a real connect() against the broker before
     * ACKing, and only persists it to EEPROM if that succeeds AND it
     * differs from what's already cached. A rejected pair (result 7 /
     * UNAUTHORIZED) leaves any previously-good credentials untouched on
     * the controller side - the callback is the caller's cue to
     * reprompt.
     *
     * Uses a wider-than-normal ACK window (MQTTCRED_ACK_TIMEOUT_MS)
     * since the firmware-side verify is itself a blocking network round
     * trip, not just a local apply.
     *
     * Called by: MainActivity - the credential popup's "save" action, and
     * the 5-second long-press force-resend gesture on the Connect text
     * (resending the already-saved pair, no popup).
     *
     * @param user     Plain-text MQTT username.
     * @param pass     Plain-text MQTT password.
     * @param callback Invoked with the ACK result code once resolved (0 =
     *                 verified + adopted, 2 = malformed, 7 = broker
     *                 rejected the pair). May be null.
     * @returns void — sends the command as a side effect.
     */
    public void sendMqttCredentials(String user, String pass, AckCallback callback) { // provisions/verifies MQTT credentials on controller
        Log.v("DATA_S", "Sending MQTT credentials for user: " + user); // verbose log (username only, never the password)
        byte[] userBytes = user.getBytes(StandardCharsets.UTF_8);      // UTF-8 encode the username
        byte[] passBytes = pass.getBytes(StandardCharsets.UTF_8);      // UTF-8 encode the password
        byte[] payload = new byte[1 + userBytes.length + 1 + passBytes.length]; // len-prefixed user + len-prefixed pass
        int i = 0;                                                       // write cursor into the payload array
        payload[i++] = (byte) userBytes.length;                         // write username length prefix
        System.arraycopy(userBytes, 0, payload, i, userBytes.length); i += userBytes.length; // write username bytes
        payload[i++] = (byte) passBytes.length;                         // write password length prefix
        System.arraycopy(passBytes, 0, payload, i, passBytes.length);   // write password bytes
        _send(ProtocolOpcodes.Opcode.SET_MQTT_CREDENTIALS, payload, callback); // send with the result callback wired
        Log.i("DATA_S", "[SET_MQTT_CREDENTIALS] # MQTT CREDENTIALS [user=" + user + "]"); // never log the password
    }
}

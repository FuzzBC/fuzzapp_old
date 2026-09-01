package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        WidgetStatusFetcher.java
 * Description: Headless equivalent of DataSend/DataReceive/MqttTransport's
 *              climate/diffuser handling, deliberately NOT reusing those
 *              classes directly - they're all built around a live
 *              MainActivity (toasts, console lines, UI-thread posts) that
 *              doesn't exist while WidgetUpdateWorker runs in the
 *              background with no Activity alive.
 *
 *              Sends WIDGET_STATUS_QUERY (opcode 0x38) and waits for
 *              exactly ONE TELEM_WIDGET_STATUS (0x39) reply - a minimal,
 *              single-purpose exchange added specifically for this
 *              fetcher, replacing an earlier version that sent the full
 *              HELLO handshake and had to wait on 3 separate telemetry
 *              frames (TELEM_CLIMATE/TELEM_DIFFUSER_USAGE/TELEM_STATUS) to
 *              land before it could complete. One request/one reply
 *              shrinks the window a background MQTT connection needs to
 *              survive down to the minimum possible - see AppLink.cpp's
 *              handleWidgetStatusQuery() on the firmware side and
 *              protocol_table.json for the wire format.
 *
 *              Same fallback order the live app already uses (see
 *              DataSend._transmit()): try local UDP first, only fall back
 *              to MQTT cloud if nothing answers on the LAN.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.content.Context;                                       // Android context for prefs access
import android.content.SharedPreferences;                             // reads cached MQTT credentials/widget cache
import android.util.Log;                                              // diagnostic logging throughout both transports

import com.fuzz.colors.protocol.Frame;                                // binary v1 frame build/parse
import com.fuzz.colors.protocol.ProtocolOpcodes;                      // opcode constants and payload pack/unpack

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;             // Paho delivery-confirmation token (unused)
import org.eclipse.paho.client.mqttv3.MqttCallback;                   // Paho callback interface for this short-lived client
import org.eclipse.paho.client.mqttv3.MqttClient;                     // the short-lived MQTT client for this fetch
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;             // connection options (auth, timeout, clean session)
import org.eclipse.paho.client.mqttv3.MqttException;                  // Paho's typed connect/publish failure exception
import org.eclipse.paho.client.mqttv3.MqttMessage;                    // wraps a published/received payload
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;      // in-memory (non-durable) message persistence

import java.io.IOException;                                           // thrown by UDP socket I/O
import java.net.DatagramPacket;                                       // UDP query/reply packets
import java.net.DatagramSocket;                                       // the local UDP socket
import java.net.InetAddress;                                          // resolves the board's IP for the UDP query
import java.net.SocketTimeoutException;                               // thrown when the UDP receive times out
import java.util.concurrent.CountDownLatch;                           // signals when the MQTT reply has arrived
import java.util.concurrent.TimeUnit;                                 // time unit for the MQTT await timeout

class WidgetStatusFetcher {                                           // headless local-UDP/MQTT status fetch for the widget

    private static final String TAG = "WIDGET_FETCH";                // log tag for this class

    private static final int DIFFUSER_PCT_UNKNOWN = 0xFF;            // diffuser_pct sentinel meaning "not enough refill history yet" - see TELEM_WIDGET_STATUS's protocol note

    /** One fetch attempt's outcome - fields are null wherever that particular reading wasn't in the reply. */
    static final class Result {                                      // one fetch attempt's outcome
        final Integer tempC, humPct, diffuserPct;                     // temperature/humidity/diffuser percent, null if unknown
        final Boolean noWater;                                         // out-of-water flag
        /** "WIFI" (answered over local UDP) or "CLOUD" (answered over MQTT). Never null on a non-null Result. */
        final String transport;                                        // which transport produced this result

        /**
         * Creates one fetch attempt's result.
         *
         * @param tempC       Temperature, or null if unknown.
         * @param humPct      Humidity percent, or null if unknown.
         * @param diffuserPct Diffuser refill percent, or null if unknown.
         * @param noWater     Out-of-water flag.
         * @param transport   "WIFI" or "CLOUD".
         */
        Result(Integer tempC, Integer humPct, Integer diffuserPct, Boolean noWater, String transport) { // stores the fetched fields
            this.tempC = tempC;                                        // save temperature
            this.humPct = humPct;                                      // save humidity
            this.diffuserPct = diffuserPct;                            // save diffuser percent
            this.noWater = noWater;                                    // save out-of-water flag
            this.transport = transport;                                // save which transport answered
        }
    }

    private static final int UDP_TIMEOUT_MS  = 3000;                 // local UDP fetch timeout, ms
    private static final int MQTT_TIMEOUT_MS = 8000;                 // MQTT cloud fetch timeout, ms

    /**
     * Why the most recent fetch() call returned null - one line per
     * transport that was actually attempted, e.g. "UDP: timed out - board
     * didn't answer; MQTT: no cloud credentials provisioned;".
     * Meaningless/stale whenever the last fetch() succeeded - read this
     * only right after a null result. Not thread-safe against overlapping
     * fetch() calls, but WidgetUpdateWorker only ever runs one at a time.
     */
    static volatile String lastFailReason = null;                    // explains why the most recent fetch() returned null

    /**
     * Tries local UDP, then MQTT cloud. Returns null if neither transport
     * produced a usable reply within its own timeout (board fully
     * unreachable - caller should keep whatever it last cached). On a
     * null return, lastFailReason explains why each transport that was
     * actually tried came back empty.
     *
     * @param ctx Context used to resolve prefs.
     * @returns The fetched Result, or null if neither transport answered.
     */
    static Result fetch(Context ctx) {                               // tries local UDP then MQTT cloud for status
        Log.d(TAG, "fetch() starting - trying local UDP first");       // log the fetch attempt start
        StringBuilder reason = new StringBuilder();                     // accumulates per-transport failure reasons
        Result local = _fetchLocalUdp(reason);                          // try local UDP first
        if (local != null) {                                             // UDP produced a usable reply
            Log.d(TAG, "fetch() resolved over WIFI");                    // log the success
            return local;                                                 // return the UDP result
        }
        Log.d(TAG, "local UDP produced nothing - falling back to MQTT cloud"); // log the fallback
        Result cloud = _fetchMqttCloud(ctx, reason);                    // fall back to MQTT cloud
        if (cloud != null) {                                             // MQTT produced a usable reply
            Log.d(TAG, "fetch() resolved over CLOUD");                   // log the success
            return cloud;                                                 // return the MQTT result
        }
        lastFailReason = reason.length() > 0 ? reason.toString() : "unknown failure"; // record the combined failure reason
        Log.d(TAG, "fetch() FAILED - neither transport answered - " + lastFailReason); // log the overall failure
        return null;                                                     // neither transport answered
    }

    // --------------------------------------------------------
    // Local UDP
    // --------------------------------------------------------
    /**
     * Queries the board directly over local UDP.
     *
     * @param reason Accumulates a failure explanation if this attempt fails.
     * @returns The fetched Result, or null if UDP produced nothing usable.
     */
    private static Result _fetchLocalUdp(StringBuilder reason) {    // queries board directly over local UDP
        // Bound to ARDUINO_PORT, not an ephemeral port - the firmware doesn't
        // do symmetric UDP (reply to whatever port asked). It replies to a
        // FIXED port (APP_UDP_PORT, same constant as ARDUINO_PORT) because it
        // also uses that same channel for unsolicited pushes with no request
        // to reply to. DataReceive.init() already binds the live app's own
        // socket there for exactly this reason; this fetcher needs to match
        // it or the board's reply lands on a port nothing is listening on.
        //
        // setReuseAddress lets this short-lived socket coexist with the live
        // app's own long-lived one when both happen to be bound at once - but
        // "coexist" only means bind() doesn't throw. With plain SO_REUSEADDR
        // (no SO_REUSEPORT) a later bind to the same port can silently steal
        // subsequent datagrams from the earlier-bound socket instead of both
        // receiving them, so if the app is actively awaiting a reply on this
        // exact port when this runs, ITS reply can land here instead and the
        // app sees a false "NO ACK". DataReceive.isReceivingActively() is the
        // narrow guard for that specific collision window (foregrounded app,
        // mid-command) - skip straight to MQTT cloud instead of racing it.
        if (DataReceive.isReceivingActively()) {                        // live app is actively using this exact port
            Log.v(TAG, "skipping local UDP - live app is actively receiving on this port"); // log the skip
            reason.append("UDP: skipped - app was actively using the socket; "); // record the reason
            return null;                                                 // avoid colliding with the live app's own receive
        }
        try (DatagramSocket socket = new DatagramSocket(null)) {        // unbound socket, bound explicitly below
            socket.setReuseAddress(true);                                // allow coexisting with the live app's socket
            socket.bind(new java.net.InetSocketAddress(DataSend.ARDUINO_PORT)); // bind to the fixed reply port
            socket.setSoTimeout(UDP_TIMEOUT_MS);                         // cap how long receive() blocks
            byte[] query = Frame.build(ProtocolOpcodes.Opcode.WIDGET_STATUS_QUERY, 0, 0, new byte[0]); // build the query frame
            socket.send(new DatagramPacket(query, query.length,
                    InetAddress.getByName(DataSend.ARDUINO_IP), DataSend.ARDUINO_PORT)); // send the query to the board

            long deadline = System.currentTimeMillis() + UDP_TIMEOUT_MS; // overall deadline for this attempt
            byte[] buf = new byte[512];                                  // receive buffer
            while (System.currentTimeMillis() < deadline) {              // loop until the deadline or a usable reply
                DatagramPacket packet = new DatagramPacket(buf, buf.length); // packet to receive into
                try {
                    socket.receive(packet);                               // block for the next datagram
                } catch (SocketTimeoutException e) {
                    break;                                                 // no more time left, give up on UDP
                }
                byte[] data = java.util.Arrays.copyOf(packet.getData(), packet.getLength()); // trim to the actual received length
                Frame.Parsed f = Frame.parse(data, data.length);          // parse as a binary v1 frame
                if (!f.ok) { Log.v(TAG, "UDP: malformed frame, [" + data.length + "] bytes"); continue; } // skip malformed frames
                if (f.opcode != (ProtocolOpcodes.Opcode.TELEM_WIDGET_STATUS & 0xFF)) continue; // skip anything but the expected reply
                ProtocolOpcodes.TelemWidgetStatusPayload p = ProtocolOpcodes.TelemWidgetStatusPayload.unpack(f.payload, 0); // decode the payload
                Result r = _fromPayload(p, "WIFI");                       // convert to a Result, tagged as WIFI
                Log.d(TAG, "UDP: got temp=[" + r.tempC + "] hum=[" + r.humPct + "] diffuserPct=[" + r.diffuserPct + "] noWater=[" + r.noWater + "]"); // log the parsed result
                return r;                                                  // return the successful result
            }
            Log.d(TAG, "UDP: timed out with nothing usable - board not reachable on the LAN"); // log the timeout
            reason.append("UDP: timed out - board didn't answer; ");     // record the reason
            return null;                                                  // UDP produced nothing usable
        } catch (IOException e) {                                        // socket bind/send/receive failure
            Log.d(TAG, "UDP: IOException - " + e.getMessage());          // log the failure
            reason.append("UDP: ").append(e.getClass().getSimpleName()).append(" - ").append(e.getMessage()).append("; "); // record the reason
            return null;                                                  // UDP attempt failed
        }
    }

    // --------------------------------------------------------
    // MQTT cloud
    // --------------------------------------------------------
    /**
     * Queries the board over MQTT cloud with retry, or reuses the live
     * app's own session if one is already up.
     *
     * @param ctx    Context used to resolve prefs.
     * @param reason Accumulates a failure explanation if this attempt fails.
     * @returns The fetched Result, or null if MQTT produced nothing usable.
     */
    private static Result _fetchMqttCloud(Context ctx, StringBuilder reason) { // queries board over MQTT cloud with retry
        SharedPreferences prefs = ctx.getSharedPreferences(MqttTransport.PREFS_NAME, Context.MODE_PRIVATE); // open credential prefs
        String user = prefs.getString(MqttTransport.KEY_USER, null);     // cached MQTT username
        String pass = prefs.getString(MqttTransport.KEY_PASS, null);     // cached MQTT password
        if (user == null || user.isEmpty() || pass == null || pass.isEmpty()) { // no usable credentials
            Log.d(TAG, "MQTT: no cloud credentials provisioned - skipping"); // log the skip
            reason.append("MQTT: no cloud credentials provisioned; ");   // record the reason
            return null;   // see MqttTransport class doc
        }
        // isLiveSessionUp() is a pure in-memory flag (not tied to any
        // client id) that's true whenever the live foreground app already
        // holds an MQTT session - MainActivity only tears it down in
        // onDestroy(), NOT onPause(), so a merely-backgrounded app can hold
        // it for a long time. When true, StatusManager is ALREADY pushing
        // every fresh reading straight into this exact widget cache (see
        // WidgetScheduling.pushLiveUpdate()), so read that back as a
        // genuine success instead of dialing a second, redundant connection.
        if (MqttTransport.isLiveSessionUp()) {                           // the live app already holds a session
            SharedPreferences widgetPrefs = ctx.getSharedPreferences(WidgetScheduling.PREFS_NAME, Context.MODE_PRIVATE); // open the widget cache prefs
            int temp = widgetPrefs.getInt(WidgetScheduling.KEY_TEMP, Integer.MIN_VALUE); // cached temperature, sentinel if unknown
            int hum  = widgetPrefs.getInt(WidgetScheduling.KEY_HUM, Integer.MIN_VALUE); // cached humidity, sentinel if unknown
            int pct  = widgetPrefs.getInt(WidgetScheduling.KEY_DIFFUSER_PCT, Integer.MIN_VALUE); // cached diffuser percent, sentinel if unknown
            boolean noWater  = widgetPrefs.getBoolean(WidgetScheduling.KEY_NO_WATER, false); // cached out-of-water flag
            String  transport = widgetPrefs.getString(WidgetScheduling.KEY_TRANSPORT, "CLOUD"); // cached last-used transport
            Log.v(TAG, "MQTT: app already holds the live session - reusing its cached data instead of a redundant/colliding connect"); // log the reuse
            return new Result(
                    temp == Integer.MIN_VALUE ? null : temp,               // null if never cached
                    hum  == Integer.MIN_VALUE ? null : hum,                 // null if never cached
                    pct  == Integer.MIN_VALUE ? null : pct,                 // null if never cached
                    noWater,
                    transport);                                             // build the result from the cache, no new connection needed
        }

        String deviceId = prefs.getString(MqttTransport.KEY_DEVICE_ID, MqttTransport.DEFAULT_DEVICE_ID); // resolve the target device id
        String topicC2D = MqttTransport.TOPIC_BASE + deviceId + MqttTransport.TOPIC_C2D_SUFFIX; // this fetcher publishes here
        String topicD2C = MqttTransport.TOPIC_BASE + deviceId + MqttTransport.TOPIC_D2C_SUFFIX; // this fetcher subscribes here

        // Up to 2 tries total - a brief, one-off connection drop is likely
        // to succeed on an immediate retry regardless of cause. Each
        // attempt gets its own unique client id (never the app's shared
        // one, and never reused between attempts) so a not-yet-cleaned-up
        // session from a prior attempt can't collide with the next one.
        for (int attempt = 1; attempt <= 2; attempt++) {                 // up to two attempts total
            String attemptClientId = "FuZzWidget-" + System.currentTimeMillis() + "-a" + attempt; // unique per-attempt client id
            Result r = _mqttAttempt(attemptClientId, user, pass, topicC2D, topicD2C, attempt, reason); // run one full connect/subscribe/publish/await
            if (r != null) return r;                                       // succeeded, return immediately
            if (attempt == 1) {                                            // first attempt failed, retry once
                Log.d(TAG, "MQTT: attempt 1 failed, retrying once");       // log the retry
                try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; } // brief pause before retry
            }
        }
        return null;                                                       // both attempts failed
    }

    /**
     * Runs one connect+subscribe+publish+await attempt - see
     * _fetchMqttCloud()'s retry loop above.
     *
     * @param clientId Unique client id for this attempt.
     * @param user     MQTT username.
     * @param pass     MQTT password.
     * @param topicC2D Topic to publish the query on.
     * @param topicD2C Topic to await the reply on.
     * @param attempt  1-based attempt number, for logging.
     * @param reason   Accumulates a failure explanation if this attempt fails.
     * @returns The fetched Result, or null if this attempt failed.
     */
    private static Result _mqttAttempt(String clientId, String user, String pass, String topicC2D, String topicD2C, int attempt, StringBuilder reason) { // one connect/publish/await MQTT attempt
        MqttClient client = null;                                          // the short-lived client for this attempt
        // Which blocking call is in flight when/if an exception lands in the
        // catch block below - connect() succeeding then subscribe()/publish()
        // throwing "connection lost" is a very different failure (session
        // established, then dropped a moment later) from connect() itself
        // never landing. Included in the reason text so TERM shows which one.
        String step = "connect";                                           // tracks which blocking call is currently in flight
        try {
            String uri = "ssl://" + MqttTransport.MQTT_HOST + ":" + MqttTransport.MQTT_PORT; // broker URI
            client = new MqttClient(uri, clientId, new MemoryPersistence()); // build the short-lived client

            final ProtocolOpcodes.TelemWidgetStatusPayload[] resultHolder = { null }; // mutable holder for the decoded reply
            final CountDownLatch got = new CountDownLatch(1);              // signals when the reply has arrived

            client.setCallback(new MqttCallback() {                        // Paho callback for this short-lived client
                @Override public void connectionLost(Throwable cause) { }  // no-op: failure surfaces via the await timeout instead

                @Override public void messageArrived(String topic, MqttMessage message) { // fires on the expected reply
                    byte[] raw = message.getPayload();                       // raw reply bytes
                    if (raw.length == 0) return;                             // ignore empty payloads
                    Frame.Parsed f = Frame.parse(raw, raw.length);           // parse as a binary v1 frame
                    if (!f.ok) return;                                       // ignore malformed frames
                    if (f.opcode != (ProtocolOpcodes.Opcode.TELEM_WIDGET_STATUS & 0xFF)) return; // ignore anything but the expected reply
                    resultHolder[0] = ProtocolOpcodes.TelemWidgetStatusPayload.unpack(f.payload, 0); // decode and store the payload
                    Log.v(TAG, "MQTT: rx TELEM_WIDGET_STATUS on [" + topic + "] [" + raw.length + "] bytes"); // log receipt
                    got.countDown();                                          // release the awaiting thread
                }

                @Override public void deliveryComplete(IMqttDeliveryToken token) { } // unused, QoS 0
            });

            MqttConnectOptions opts = new MqttConnectOptions();            // connection options for this attempt
            opts.setUserName(user);                                        // set username
            opts.setPassword(pass.toCharArray());                          // set password
            opts.setCleanSession(true);                                    // no persisted broker-side session state
            opts.setConnectionTimeout(MQTT_TIMEOUT_MS / 1000);             // connect timeout, seconds
            client.connect(opts);                                          // dial the broker
            MqttTransport.markLiveSessionUp();                             // mark the shared "session up" flag for this attempt

            step = "subscribe";                                             // now waiting on subscribe()
            client.subscribe(topicD2C);                                    // subscribe to the reply topic

            step = "publish";                                               // now waiting on publish()
            byte[] query = Frame.build(ProtocolOpcodes.Opcode.WIDGET_STATUS_QUERY, 0, 0, new byte[0]); // build the query frame
            client.publish(topicC2D, query, 0, false);                     // publish the query to the controller

            step = "await";                                                 // now waiting on the reply
            got.await(MQTT_TIMEOUT_MS, TimeUnit.MILLISECONDS);             // block until the reply arrives or times out

            if (resultHolder[0] == null) {                                  // no reply arrived in time
                Log.d(TAG, "MQTT (attempt " + attempt + "): timed out with nothing usable"); // log the timeout
                reason.append("MQTT (attempt ").append(attempt).append("): timed out - no reply from controller; "); // record the reason
                return null;                                                 // this attempt failed
            }
            Result r = _fromPayload(resultHolder[0], "CLOUD");             // convert to a Result, tagged as CLOUD
            Log.d(TAG, "MQTT: got temp=[" + r.tempC + "] hum=[" + r.humPct + "] diffuserPct=[" + r.diffuserPct + "] noWater=[" + r.noWater + "]"); // log the parsed result
            return r;                                                       // return the successful result
        } catch (Exception e) {                                             // connect/subscribe/publish/await failure
            // Reason code + a plain-English gloss (not just the raw message) -
            // Paho's message text alone ("Connection lost") doesn't
            // distinguish a broker-side rejection from the OS killing the
            // socket mid-handshake; the code + step together do.
            String detail = (e instanceof MqttException)
                    ? ("at " + step + ", reasonCode=" + ((MqttException) e).getReasonCode()
                       + " (" + _mqttReasonText(((MqttException) e).getReasonCode()) + ") " + e.getMessage())
                    : ("at " + step + ", " + e.getClass().getSimpleName() + ": " + e.getMessage()); // format failure detail by exception type
            Log.d(TAG, "MQTT (attempt " + attempt + "): " + detail);       // log the failure
            reason.append("MQTT (attempt ").append(attempt).append("): ").append(detail).append("; "); // record the reason
            return null;                                                     // this attempt failed
        } finally {
            if (client != null) {                                           // a client was created for this attempt
                MqttTransport.markLiveSessionDown();                        // clear the shared "session up" flag
                try { client.disconnect(); client.close(); } catch (Exception ignored) { } // best-effort teardown
            }
        }
    }

    /**
     * Glosses a Paho MQTT reason code in plain English - see the Paho
     * reason codes actually worth telling apart here in
     * org.eclipse.paho.client.mqttv3.MqttException's REASON_CODE_*
     * constants for the full list.
     *
     * @param code Paho reason code.
     * @returns A short plain-English description of the code.
     */
    private static String _mqttReasonText(int code) {                // glosses a Paho MQTT reason code
        switch (code) {                                                   // map known codes to descriptions
            case 32000: return "client-side error";
            case 32100: return "broker rejected the protocol version";
            case 32101: return "broker rejected the client id";
            case 32102: return "broker unavailable";
            case 32103: return "bad username/password";
            case 32104: return "not authorized";
            case 32109: return "connection dropped after being established";
            case 32110: return "connect already in progress";
            case 32111: return "client already disconnecting";
            case 32113: return "connect timed out";
            case 32202: return "client not connected for this call";
            default: return "unrecognized reason code";
        }
    }

    /**
     * Converts TELEM_WIDGET_STATUS's raw (unsigned-decoded, see
     * ProtocolOpcodes' generator note) fields to a Result, resolving
     * sentinels to null.
     *
     * @param p         Decoded payload.
     * @param transport "WIFI" or "CLOUD".
     * @returns The converted Result.
     */
    private static Result _fromPayload(ProtocolOpcodes.TelemWidgetStatusPayload p, String transport) { // converts wire payload to Result
        // temp_c is unpacked as an unsigned 0-255 by the generated Java code
        // (a pre-existing quirk shared with TelemClimatePayload - the
        // generator doesn't sign-extend i8 fields on this side) - re-sign it
        // here the same way a raw byte cast would, since -128..-1 would
        // otherwise show up as 128..255.
        int temp = (byte) p.temp_c;                                       // re-sign the unsigned-decoded byte
        Integer diffuserPct = (p.diffuser_pct == DIFFUSER_PCT_UNKNOWN) ? null : p.diffuser_pct; // resolve the "unknown" sentinel to null
        return new Result(temp, p.humidity_pct, diffuserPct, p.no_water != 0, transport); // build the final Result
    }
}

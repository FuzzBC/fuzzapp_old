package com.fuzz.colors;

/*
 * ============================================================
 *  WidgetStatusFetcher.java
 * ============================================================
 *  Headless equivalent of DataSend/DataReceive/MqttTransport's climate/
 *  diffuser handling, deliberately NOT reusing those classes directly -
 *  they're all built around a live MainActivity (toasts, console lines,
 *  UI-thread posts) that doesn't exist while WidgetUpdateWorker runs in
 *  the background with no Activity alive.
 *
 *  Sends WIDGET_STATUS_QUERY (opcode 0x38) and waits for exactly ONE
 *  TELEM_WIDGET_STATUS (0x39) reply - a minimal, single-purpose exchange
 *  added specifically for this fetcher, replacing an earlier version that
 *  sent the full HELLO handshake and had to wait on 3 separate telemetry
 *  frames (TELEM_CLIMATE/TELEM_DIFFUSER_USAGE/TELEM_STATUS) to land before
 *  it could complete. One request/one reply shrinks the window a
 *  background MQTT connection needs to survive down to the minimum
 *  possible - see AppLink.cpp's handleWidgetStatusQuery() on the firmware
 *  side and protocol_table.json for the wire format.
 *
 *  Same fallback order the live app already uses (see
 *  DataSend._transmit()): try local UDP first, only fall back to MQTT
 *  cloud if nothing answers on the LAN.
 * ============================================================
 */

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.fuzz.colors.protocol.Frame;
import com.fuzz.colors.protocol.ProtocolOpcodes;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

class WidgetStatusFetcher {

    private static final String TAG = "WIDGET_FETCH";

    /** diffuser_pct sentinel meaning "not enough refill history yet" - see TELEM_WIDGET_STATUS's protocol note. */
    private static final int DIFFUSER_PCT_UNKNOWN = 0xFF;

    /** One fetch attempt's outcome - fields are null wherever that particular reading wasn't in the reply. */
    static final class Result {
        final Integer tempC, humPct, diffuserPct;
        final Boolean noWater;
        /** "WIFI" (answered over local UDP) or "CLOUD" (answered over MQTT). Never null on a non-null Result. */
        final String transport;

        Result(Integer tempC, Integer humPct, Integer diffuserPct, Boolean noWater, String transport) {
            this.tempC = tempC;
            this.humPct = humPct;
            this.diffuserPct = diffuserPct;
            this.noWater = noWater;
            this.transport = transport;
        }
    }

    private static final int UDP_TIMEOUT_MS  = 3000;
    private static final int MQTT_TIMEOUT_MS = 8000;

    /**
     * Why the most recent fetch() call returned null - one line per
     * transport that was actually attempted, e.g. "UDP: timed out - board
     * didn't answer; MQTT: no cloud credentials provisioned;".
     * Meaningless/stale whenever the last fetch() succeeded - read this
     * only right after a null result. Not thread-safe against overlapping
     * fetch() calls, but WidgetUpdateWorker only ever runs one at a time.
     */
    static volatile String lastFailReason = null;

    /**
     * Try local UDP, then MQTT cloud. Returns null if neither transport
     * produced a usable reply within its own timeout (board fully
     * unreachable - caller should keep whatever it last cached). On a null
     * return, lastFailReason explains why each transport that was actually
     * tried came back empty.
     */
    static Result fetch(Context ctx) {
        Log.d(TAG, "fetch() starting - trying local UDP first");
        StringBuilder reason = new StringBuilder();
        Result local = _fetchLocalUdp(reason);
        if (local != null) {
            Log.d(TAG, "fetch() resolved over WIFI");
            return local;
        }
        Log.d(TAG, "local UDP produced nothing - falling back to MQTT cloud");
        Result cloud = _fetchMqttCloud(ctx, reason);
        if (cloud != null) {
            Log.d(TAG, "fetch() resolved over CLOUD");
            return cloud;
        }
        lastFailReason = reason.length() > 0 ? reason.toString() : "unknown failure";
        Log.d(TAG, "fetch() FAILED - neither transport answered - " + lastFailReason);
        return null;
    }

    // --------------------------------------------------------
    // Local UDP
    // --------------------------------------------------------
    private static Result _fetchLocalUdp(StringBuilder reason) {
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
        if (DataReceive.isReceivingActively()) {
            Log.v(TAG, "skipping local UDP - live app is actively receiving on this port");
            reason.append("UDP: skipped - app was actively using the socket; ");
            return null;
        }
        try (DatagramSocket socket = new DatagramSocket(null)) {
            socket.setReuseAddress(true);
            socket.bind(new java.net.InetSocketAddress(DataSend.ARDUINO_PORT));
            socket.setSoTimeout(UDP_TIMEOUT_MS);
            byte[] query = Frame.build(ProtocolOpcodes.Opcode.WIDGET_STATUS_QUERY, 0, 0, new byte[0]);
            socket.send(new DatagramPacket(query, query.length,
                    InetAddress.getByName(DataSend.ARDUINO_IP), DataSend.ARDUINO_PORT));

            long deadline = System.currentTimeMillis() + UDP_TIMEOUT_MS;
            byte[] buf = new byte[512];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException e) {
                    break;
                }
                byte[] data = java.util.Arrays.copyOf(packet.getData(), packet.getLength());
                Frame.Parsed f = Frame.parse(data, data.length);
                if (!f.ok) { Log.v(TAG, "UDP: malformed frame, [" + data.length + "] bytes"); continue; }
                if (f.opcode != (ProtocolOpcodes.Opcode.TELEM_WIDGET_STATUS & 0xFF)) continue;
                ProtocolOpcodes.TelemWidgetStatusPayload p = ProtocolOpcodes.TelemWidgetStatusPayload.unpack(f.payload, 0);
                Result r = _fromPayload(p, "WIFI");
                Log.d(TAG, "UDP: got temp=[" + r.tempC + "] hum=[" + r.humPct + "] diffuserPct=[" + r.diffuserPct + "] noWater=[" + r.noWater + "]");
                return r;
            }
            Log.d(TAG, "UDP: timed out with nothing usable - board not reachable on the LAN");
            reason.append("UDP: timed out - board didn't answer; ");
            return null;
        } catch (IOException e) {
            Log.d(TAG, "UDP: IOException - " + e.getMessage());
            reason.append("UDP: ").append(e.getClass().getSimpleName()).append(" - ").append(e.getMessage()).append("; ");
            return null;
        }
    }

    // --------------------------------------------------------
    // MQTT cloud
    // --------------------------------------------------------
    private static Result _fetchMqttCloud(Context ctx, StringBuilder reason) {
        SharedPreferences prefs = ctx.getSharedPreferences(MqttTransport.PREFS_NAME, Context.MODE_PRIVATE);
        String user = prefs.getString(MqttTransport.KEY_USER, null);
        String pass = prefs.getString(MqttTransport.KEY_PASS, null);
        if (user == null || user.isEmpty() || pass == null || pass.isEmpty()) {
            Log.d(TAG, "MQTT: no cloud credentials provisioned - skipping");
            reason.append("MQTT: no cloud credentials provisioned; ");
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
        if (MqttTransport.isLiveSessionUp()) {
            SharedPreferences widgetPrefs = ctx.getSharedPreferences(WidgetScheduling.PREFS_NAME, Context.MODE_PRIVATE);
            int temp = widgetPrefs.getInt(WidgetScheduling.KEY_TEMP, Integer.MIN_VALUE);
            int hum  = widgetPrefs.getInt(WidgetScheduling.KEY_HUM, Integer.MIN_VALUE);
            int pct  = widgetPrefs.getInt(WidgetScheduling.KEY_DIFFUSER_PCT, Integer.MIN_VALUE);
            boolean noWater  = widgetPrefs.getBoolean(WidgetScheduling.KEY_NO_WATER, false);
            String  transport = widgetPrefs.getString(WidgetScheduling.KEY_TRANSPORT, "CLOUD");
            Log.v(TAG, "MQTT: app already holds the live session - reusing its cached data instead of a redundant/colliding connect");
            return new Result(
                    temp == Integer.MIN_VALUE ? null : temp,
                    hum  == Integer.MIN_VALUE ? null : hum,
                    pct  == Integer.MIN_VALUE ? null : pct,
                    noWater,
                    transport);
        }

        String deviceId = prefs.getString(MqttTransport.KEY_DEVICE_ID, MqttTransport.DEFAULT_DEVICE_ID);
        String topicC2D = MqttTransport.TOPIC_BASE + deviceId + MqttTransport.TOPIC_C2D_SUFFIX;
        String topicD2C = MqttTransport.TOPIC_BASE + deviceId + MqttTransport.TOPIC_D2C_SUFFIX;

        // Up to 2 tries total - a brief, one-off connection drop is likely
        // to succeed on an immediate retry regardless of cause. Each
        // attempt gets its own unique client id (never the app's shared
        // one, and never reused between attempts) so a not-yet-cleaned-up
        // session from a prior attempt can't collide with the next one.
        for (int attempt = 1; attempt <= 2; attempt++) {
            String attemptClientId = "FuZzWidget-" + System.currentTimeMillis() + "-a" + attempt;
            Result r = _mqttAttempt(attemptClientId, user, pass, topicC2D, topicD2C, attempt, reason);
            if (r != null) return r;
            if (attempt == 1) {
                Log.d(TAG, "MQTT: attempt 1 failed, retrying once");
                try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        }
        return null;
    }

    /** One connect+subscribe+publish+await attempt - see _fetchMqttCloud()'s retry loop above. */
    private static Result _mqttAttempt(String clientId, String user, String pass, String topicC2D, String topicD2C, int attempt, StringBuilder reason) {
        MqttClient client = null;
        // Which blocking call is in flight when/if an exception lands in the
        // catch block below - connect() succeeding then subscribe()/publish()
        // throwing "connection lost" is a very different failure (session
        // established, then dropped a moment later) from connect() itself
        // never landing. Included in the reason text so TERM shows which one.
        String step = "connect";
        try {
            String uri = "ssl://" + MqttTransport.MQTT_HOST + ":" + MqttTransport.MQTT_PORT;
            client = new MqttClient(uri, clientId, new MemoryPersistence());

            final ProtocolOpcodes.TelemWidgetStatusPayload[] resultHolder = { null };
            final CountDownLatch got = new CountDownLatch(1);

            client.setCallback(new MqttCallback() {
                @Override public void connectionLost(Throwable cause) { }

                @Override public void messageArrived(String topic, MqttMessage message) {
                    byte[] raw = message.getPayload();
                    if (raw.length == 0) return;
                    Frame.Parsed f = Frame.parse(raw, raw.length);
                    if (!f.ok) return;
                    if (f.opcode != (ProtocolOpcodes.Opcode.TELEM_WIDGET_STATUS & 0xFF)) return;
                    resultHolder[0] = ProtocolOpcodes.TelemWidgetStatusPayload.unpack(f.payload, 0);
                    Log.v(TAG, "MQTT: rx TELEM_WIDGET_STATUS on [" + topic + "] [" + raw.length + "] bytes");
                    got.countDown();
                }

                @Override public void deliveryComplete(IMqttDeliveryToken token) { }
            });

            MqttConnectOptions opts = new MqttConnectOptions();
            opts.setUserName(user);
            opts.setPassword(pass.toCharArray());
            opts.setCleanSession(true);
            opts.setConnectionTimeout(MQTT_TIMEOUT_MS / 1000);
            client.connect(opts);
            MqttTransport.markLiveSessionUp();

            step = "subscribe";
            client.subscribe(topicD2C);

            step = "publish";
            byte[] query = Frame.build(ProtocolOpcodes.Opcode.WIDGET_STATUS_QUERY, 0, 0, new byte[0]);
            client.publish(topicC2D, query, 0, false);

            step = "await";
            got.await(MQTT_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            if (resultHolder[0] == null) {
                Log.d(TAG, "MQTT (attempt " + attempt + "): timed out with nothing usable");
                reason.append("MQTT (attempt ").append(attempt).append("): timed out - no reply from controller; ");
                return null;
            }
            Result r = _fromPayload(resultHolder[0], "CLOUD");
            Log.d(TAG, "MQTT: got temp=[" + r.tempC + "] hum=[" + r.humPct + "] diffuserPct=[" + r.diffuserPct + "] noWater=[" + r.noWater + "]");
            return r;
        } catch (Exception e) {
            // Reason code + a plain-English gloss (not just the raw message) -
            // Paho's message text alone ("Connection lost") doesn't
            // distinguish a broker-side rejection from the OS killing the
            // socket mid-handshake; the code + step together do.
            String detail = (e instanceof MqttException)
                    ? ("at " + step + ", reasonCode=" + ((MqttException) e).getReasonCode()
                       + " (" + _mqttReasonText(((MqttException) e).getReasonCode()) + ") " + e.getMessage())
                    : ("at " + step + ", " + e.getClass().getSimpleName() + ": " + e.getMessage());
            Log.d(TAG, "MQTT (attempt " + attempt + "): " + detail);
            reason.append("MQTT (attempt ").append(attempt).append("): ").append(detail).append("; ");
            return null;
        } finally {
            if (client != null) {
                MqttTransport.markLiveSessionDown();
                try { client.disconnect(); client.close(); } catch (Exception ignored) { }
            }
        }
    }

    /** Plain-English gloss for the Paho reason codes actually worth telling apart here - see org.eclipse.paho.client.mqttv3.MqttException's REASON_CODE_* constants for the full list. */
    private static String _mqttReasonText(int code) {
        switch (code) {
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

    /** TELEM_WIDGET_STATUS's raw (unsigned-decoded, see ProtocolOpcodes' generator note) fields -> a Result, sentinels resolved to null. */
    private static Result _fromPayload(ProtocolOpcodes.TelemWidgetStatusPayload p, String transport) {
        // temp_c is unpacked as an unsigned 0-255 by the generated Java code
        // (a pre-existing quirk shared with TelemClimatePayload - the
        // generator doesn't sign-extend i8 fields on this side) - re-sign it
        // here the same way a raw byte cast would, since -128..-1 would
        // otherwise show up as 128..255.
        int temp = (byte) p.temp_c;
        Integer diffuserPct = (p.diffuser_pct == DIFFUSER_PCT_UNKNOWN) ? null : p.diffuser_pct;
        return new Result(temp, p.humidity_pct, diffuserPct, p.no_water != 0, transport);
    }
}

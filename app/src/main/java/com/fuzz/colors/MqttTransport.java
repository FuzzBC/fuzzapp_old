package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        MqttTransport.java
 * Description: Cloud transport to the controller over HiveMQ Cloud (MQTT
 *              over TLS, port 8883). PROTOCOL ADAPTATION: the old single
 *              duplex topic ("LEDs/cmd") + 1-byte sender-tag echo filter is
 *              replaced by TWO one-way topics per 01_PROTOCOL.md SS5 - the
 *              topic split removes the self-echo problem structurally, so
 *              there's no tag byte to strip anymore:
 *
 *                OUT  publish(frame)   -&gt; fuzz/&lt;deviceId&gt;/b/c2d (controller&lt;-app)
 *                IN   messageArrived() -&gt; fuzz/&lt;deviceId&gt;/b/d2c (controller-&gt;app)
 *
 *              Payloads are raw binary v1 frames now (see
 *              com.fuzz.colors.protocol), byte-identical to the UDP
 *              variant, so the same command builders (DATAs) and the same
 *              parser (DATAr.onCloudMessage) are reused unchanged - MQTT
 *              only swaps the pipe. The ACK layer in DATAs therefore works
 *              over the cloud too: ACK frames come back on the d2c topic
 *              and are fed into the same DATAr -&gt; DataSend.ackResolve()
 *              path.
 *
 *              &lt;deviceId&gt; was originally the SmartTV's own WiFi MAC,
 *              auto-learned by the app over local UDP (TELEM_DEVICE_ID,
 *              see DataReceive) since there was no other discovery channel
 *              - but that requires one local connection to bootstrap,
 *              which isn't always possible (e.g. away from the home
 *              network). DEFAULT_DEVICE_ID below is now a FIXED value
 *              (MQTT_DEVICE_ID_VALUE in the firmware's WiFiCredentials.h)
 *              both ends know from the start, so there's no bootstrap step
 *              at all - setDeviceId()/getDeviceId() and the
 *              TELEM_DEVICE_ID path are still here as a harmless no-op
 *              safety net in case the two ever drift.
 *
 *              Transport choice (see DATAs._transmit / Main._TransportAvailable):
 *                WiFi up   -&gt; local UDP  (fast, LAN)
 *                WiFi down -&gt; this MQTT  (works off the controller's network)
 *
 *              Dependency (app/build.gradle):
 *                implementation 'org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5'
 *
 *              TLS: HiveMQ uses a Let's Encrypt chain, trusted by
 *              Android's system store, so the JVM default SSL socket
 *              factory is used (no bundled CA needed).
 *
 *              Wire-level tracing (Debug dialog "MQTT LOG" toggle - see
 *              MainActivity._MqttLogEnabled()): every publish/receive
 *              prints as "MQTT S [...]" / "MQTT R [...]" in the in-app
 *              console when ON. OFF (default) keeps the console to
 *              summary lines only (CLOUD ON/LOST/...).
 *
 *              Credentials: MQTT_USER/MQTT_PASS are provisioned
 *              per-device: MainActivity pops a username/password dialog
 *              the first time cloud mode is needed and none are saved,
 *              caches them in SharedPreferences (FuZz_MqttCred, plain
 *              MODE_PRIVATE like the rest of the app's local prefs), and
 *              pushes them to the controller over local UDP
 *              (DataSend.sendMqttCredentials()) so both ends agree - see
 *              MQTTCRED::cmdSetCredentials() in the firmware. connect()
 *              below is simply a no-op until hasCredentials() is true.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.content.Context;                                       // Android context for prefs/content resolver access
import android.content.SharedPreferences;                             // stores cached credentials/device id/decline flag
import android.provider.Settings;                                     // ANDROID_ID source for the stable MQTT client id
import android.util.Log;                                              // diagnostic logging throughout connect/publish/receive

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;             // Paho delivery-confirmation token (unused at QoS 0)
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;           // Paho callback interface for connect/message/loss events
import org.eclipse.paho.client.mqttv3.MqttClient;                     // the MQTT client itself
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;             // connection options (auth, timeouts, clean session)
import org.eclipse.paho.client.mqttv3.MqttException;                  // Paho's typed connect/publish failure exception
import org.eclipse.paho.client.mqttv3.MqttMessage;                    // wraps a published/received payload
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;      // in-memory (non-durable) message persistence

public class MqttTransport {                                          // HiveMQ Cloud MQTT transport to the controller

    // --------------------------------------------------------
    // Broker config - must match the firmware MQTT_* defines
    // --------------------------------------------------------
    public static final String MQTT_HOST = "cb6c04d1ec6d4bf7b31ec5533ff91102.s1.eu.hivemq.cloud"; // cluster URL, no scheme (built into an ssl:// URI below)
    public static final int    MQTT_PORT = 8883;                     // TLS port
    public static final String TOPIC_BASE = "fuzz/";                 // shared topic prefix
    public static final String TOPIC_C2D_SUFFIX = "/b/c2d";   // this app publishes here
    public static final String TOPIC_D2C_SUFFIX = "/b/d2c";   // this app subscribes here
    public static final String DEFAULT_DEVICE_ID = "smarttvr4a"; // must match MQTT_DEVICE_ID_VALUE in the firmware's WiFiCredentials.h exactly - see class doc

    private static final int KEEPALIVE_S = 30;                       // MQTT keep-alive interval, seconds
    private static final int CONNECT_TO_S = 15;                      // connection timeout, seconds

    // --------------------------------------------------------
    // Credential storage (SharedPreferences - see class doc above)
    // --------------------------------------------------------
    // Package-private (not private): WidgetStatusFetcher reads the same
    // cached credentials for its own short-lived MQTT connection - same
    // single source of truth as the topic constants above.
    static final String PREFS_NAME  = "FuZz_MqttCred";               // SharedPreferences file name for cached MQTT credentials
    static final String KEY_USER    = "user";                         // key for the cached username
    static final String KEY_PASS    = "pass";                         // key for the cached password
    static final String KEY_DEVICE_ID = "device_id";                  // key for the cached (overridable) device id
    private static final String KEY_DECLINED = "declined";           // key for the "credentials dialog declined" flag

    // --------------------------------------------------------
    // Collaborators
    // --------------------------------------------------------
    private final MainActivity Main;                                  // back-reference for console logging + UI thread
    private final DataReceive   DATAr;                                 // inbound sink - cloud payloads go through the same parser as UDP

    // --------------------------------------------------------
    // State (client touched from a single worker thread)
    // --------------------------------------------------------
    private MqttClient client;                                        // the live MQTT client, or null while disconnected
    private volatile boolean connecting = false;                     // true while a connect() attempt is running - keeps connect() idempotent
    /** True once a CLOUD FAIL/LOST line has already been printed for the
     * current down-streak - the background supervisor (every SUPERVISE_MS,
     * see MainActivity) retries silently behind the scenes, but the console
     * only needs to say "it broke" once, not on every single retry.
     * Cleared on the next successful connect (see CLOUD ON below). */
    private boolean cloudDownLogged = false;                         // whether a CLOUD FAIL/LOST line was already printed this down-streak
    /** Guards `client` + `connectGeneration`, and serializes the actual
     * dial-the-broker section of tryConnect() (not just the bookkeeping
     * around it) - two tryConnect() calls close together would otherwise
     * both build a client with the SAME _clientId() and could end up
     * dialing the broker concurrently, which triggers the broker's own
     * duplicate-client-id takeover. Holding this lock across the whole
     * connect()+subscribe() call means only one CONNECT with this client
     * id is ever in flight at a time; a genuinely newer request just waits
     * its turn. connectGeneration lets a request that queued up behind the
     * lock notice a newer one already superseded it, so it can skip
     * dialing the broker entirely.
     *
     * STATIC and package-visible, not instance-private, since it turned out
     * to need to guard more than just this class: confirmed live that
     * WidgetStatusFetcher's completely separate short-lived MQTT client
     * (different client id, same account credentials) dialing the broker
     * at the same time as THIS class's own connect was exactly what caused
     * the widget's repeatable reasonCode=32109 "connection dropped after
     * being established" failure - a background reconnect from here
     * succeeded within seconds of two back-to-back widget attempts
     * failing, timestamps consistent with the broker (or something in
     * front of it) only tolerating one connection attempt in flight per
     * account at a time, regardless of client id. WidgetStatusFetcher now
     * synchronizes its own dial-the-broker section on this exact object
     * too - see its _mqttAttempt(). */
    static final Object connectLock = new Object();                  // serializes EVERY dial-the-broker section in the app, not just this class's own
    private int connectGeneration = 0;                                // bumped per tryConnect() call to detect superseded attempts
    /** Detail from the most recent tryConnect() failure (reason code +
     * message for an MqttException, exception class + message otherwise) -
     * null after a successful connect. Read by MainActivity to show a
     * specific cause instead of a one-size-fits-all "Rejected by broker"
     * hint, which used to cover bad credentials, network errors, and TLS
     * failures identically. */
    public volatile String lastConnectError;                         // detail from the most recent connect failure, null after success

    // --------------------------------------------------------
    // Constructor
    // --------------------------------------------------------
    /**
     * Creates the transport bound to its host activity and receiver.
     *
     * @param main Running MainActivity (console + UI thread + ANDROID_ID).
     * @param udpr Receiver whose parser handles cloud status packets.
     */
    public MqttTransport(MainActivity main, DataReceive udpr) {      // stores the activity and receiver references
        this.Main = main;                                              // save back-reference for console/UI access
        this.DATAr = udpr;                                             // save receiver for cloud message dispatch
    }

    // --------------------------------------------------------
    // Credential accessors
    // --------------------------------------------------------
    /**
     * Returns the credential SharedPreferences file.
     *
     * @returns The credential prefs instance.
     */
    private SharedPreferences _prefs() {                              // returns credential SharedPreferences
        return Main.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE); // open the dedicated credential prefs file
    }

    /**
     * Reports whether both a username and password are cached.
     *
     * @returns True once a username AND password are cached locally.
     */
    public boolean hasCredentials() {                                // true once user+pass cached
        SharedPreferences p = _prefs();                                // read the credential prefs
        String u = p.getString(KEY_USER, null);                        // cached username, if any
        String pw = p.getString(KEY_PASS, null);                       // cached password, if any
        return u != null && !u.isEmpty() && pw != null && !pw.isEmpty(); // both must be present and non-empty
    }

    /**
     * Returns the cached MQTT username.
     *
     * @returns The cached username, or "" if never saved.
     */
    public String getUser() {                                        // returns cached MQTT username
        return _prefs().getString(KEY_USER, "");                       // read cached username, default empty
    }

    /**
     * Returns the cached MQTT password.
     *
     * @returns The cached password, or "" if never saved.
     */
    public String getPass() {                                        // returns cached MQTT password
        return _prefs().getString(KEY_PASS, "");                       // read cached password, default empty
    }

    /**
     * Returns the cached (or default) controller device id, self-healing
     * any embedded NUL padding from an older build.
     *
     * @returns The cached device id, or DEFAULT_DEVICE_ID (already correct
     *          - see class doc) if never overridden. Strips any embedded
     *          NUL char before returning - a device id saved by an older
     *          build could have trailing NUL padding baked in (see
     *          DataReceive._recvDeviceId()), which corrupts every MQTT
     *          topic string built from it. Cleaning up here self-heals
     *          that retroactively, with no need to clear app data.
     */
    public String getDeviceId() {                                   // returns cached/default device id, strips NUL padding
        return sharedDeviceId(Main);                                    // delegate to the static, context-parameterised form
    }

    /**
     * Context-parameterised, static form of getDeviceId() - so
     * WidgetStatusFetcher's background fetch reads the SAME cleaned-up
     * device id this class's own live connection does, instead of the raw
     * (possibly NUL-padded) pref value directly. Same pattern as
     * sharedClientId() above, for the same reason.
     *
     * PROVEN to matter, not just a defensive nicety: this was the actual
     * root cause of the widget's repeatable reasonCode=32109 "connection
     * dropped after being established" failure. WidgetStatusFetcher used
     * to read the KEY_DEVICE_ID pref raw (no stripping) to build its
     * topicC2D/topicD2C strings; a NUL-padded cached id (see this method's
     * class doc for how that padding gets there) put a literal NUL byte
     * into the topic string. The MQTT spec forbids NUL in UTF-8 strings -
     * Paho's own client-side encoder rejects that and kills the connection
     * itself, locally, before any network round-trip even happens -
     * confirmed live via the full cause chain: "MqttException: Connection
     * lost <- IllegalArgumentException: Invalid UTF-8 char: [0]", firing
     * 5-10ms after connect() succeeded (far too fast to be the broker).
     * MqttTransport's own connect always used getDeviceId() (this method),
     * which is exactly why it never hit this.
     *
     * @param ctx Context used to resolve the cached device id pref.
     * @returns The cached device id, or DEFAULT_DEVICE_ID if never overridden, NUL-stripped either way.
     */
    static String sharedDeviceId(Context ctx) {                     // returns cached/default device id, strips NUL padding
        String id = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_DEVICE_ID, DEFAULT_DEVICE_ID);          // cached device id, default to the fixed value
        int nul = id.indexOf('\0');                                    // check for embedded NUL padding
        return (nul >= 0) ? id.substring(0, nul) : id;                 // truncate at the first NUL, if any
    }

    /**
     * Overrides the controller's MQTT topic id, reconnecting immediately
     * if a session is already live.
     *
     * DEFAULT_DEVICE_ID is already correct out of the box (fixed,
     * configured value - see class doc), so this only matters if
     * TELEM_DEVICE_ID (see DataReceive._recvDeviceId()) ever reports
     * something different, e.g. the firmware's WiFiCredentials.h was
     * reconfigured.
     *
     * @param deviceId Override for the controller's MQTT topic id.
     * @returns void — persists the override and reconnects if needed.
     */
    public void setDeviceId(String deviceId) {                      // overrides device id, reconnects if live
        if (deviceId.equals(getDeviceId())) return;                    // no-op if unchanged
        Log.d("MQTT", "setDeviceId(" + getDeviceId() + " -> " + deviceId + ")" + (isConnected() ? ", reconnecting" : "")); // log the change
        _prefs().edit().putString(KEY_DEVICE_ID, deviceId).apply();    // persist the new device id
        if (isConnected()) { disconnect(); connect(); }                // reconnect immediately so the new topic takes effect
    }

    /**
     * Caches a verified username/password pair locally. Does NOT push to
     * the controller or touch the live connection - that's MainActivity's
     * job (via DataSend.sendMqttCredentials(), called once the controller
     * has verified the same pair). Called only after that verify
     * succeeds, so what's cached here always matches what the controller
     * has stored.
     *
     * @param user Username to cache.
     * @param pass Password to cache.
     * @returns void — persists the credentials as a side effect.
     */
    public void setCredentials(String user, String pass) {         // caches a verified user/pass pair
        Log.d("MQTT", "setCredentials(user=" + user + ")");           // log the credential update (username only)
        _prefs().edit().putString(KEY_USER, user).putString(KEY_PASS, pass).apply(); // persist both values
    }

    /**
     * Reports whether the credentials dialog was explicitly dismissed.
     * MainActivity's automatic trigger (_connectMqttOrPrompt()) checks
     * this before popping the dialog again - an explicit decline means
     * "leave me alone", not "ask again in 5 seconds". Persisted (survives
     * app restart) since "don't show again" should actually mean that.
     * The 5-second-hold gesture is the only way back in - it clears this
     * via setPromptDeclined(false).
     *
     * @returns True once the user has explicitly dismissed the credentials
     *          dialog without saving anything.
     */
    public boolean isPromptDeclined() {                              // true if user dismissed credentials dialog
        return _prefs().getBoolean(KEY_DECLINED, false);               // read the persisted decline flag
    }

    /**
     * Sets the declined flag. See {@link #isPromptDeclined()}.
     *
     * @param declined New declined-flag value.
     * @returns void — persists the flag as a side effect.
     */
    public void setPromptDeclined(boolean declined) {               // sets the declined flag
        _prefs().edit().putBoolean(KEY_DECLINED, declined).apply();    // persist the new flag value
    }

    /** Result hook for tryConnect() - invoked on the main thread. */
    public interface ConnectCallback {                                // reports a connect attempt's outcome
        void onResult(boolean ok);
    }

    // --------------------------------------------------------
    // Public API
    // --------------------------------------------------------
    /**
     * Connects and subscribes using whatever credentials are currently
     * cached. Idempotent: a no-op while a connect is in flight or the
     * session is already live. A drop is NOT auto-recovered by Paho
     * itself (see tryConnect()'s opts) - the always-on transport
     * supervisor (MainActivity, every SUPERVISE_MS) calls this again on
     * its own regular cadence, which is what actually brings the session
     * back up, serialized through tryConnect() like every other caller.
     * No-op (see hasCredentials() guard below) until the app has
     * provisioned a verified username/password pair. Thin wrapper over
     * tryConnect() using whatever's currently cached.
     *
     * @returns void — starts a connect attempt as a side effect, if warranted.
     */
    public void connect() {                                          // connects/subscribes using cached credentials
        if (connecting) return;                                  // already trying
        if (client != null && client.isConnected()) return;      // already up
        if (!hasCredentials()) {
            // Nothing to connect with - MainActivity is responsible for
            // popping the credentials dialog (and provisioning the
            // controller) before cloud mode can ever come up. Not logged to
            // the in-app console here to avoid spamming it every time the
            // transport supervisor retries while off-WiFi and unprovisioned.
            Log.v("MQTT", "connect skipped - no credentials saved yet"); // verbose log, not console (avoid spam)
            return;                                                     // nothing to connect with
        }
        tryConnect(getUser(), getPass(), null);                        // attempt a session with the cached credentials
    }

    /**
     * Attempts a fresh session with a SPECIFIC candidate user/pass - not
     * necessarily what's cached in prefs. Drops any existing session
     * first (a single MqttClient can only hold one live connection, and
     * this is also what makes a credential CHANGE actually take effect
     * immediately instead of silently keeping a stale prior session). On
     * success the new session becomes the live client from then on
     * (isConnected()/publish() etc. all reflect it) - the caller decides
     * whether/when to persist the pair via setCredentials(); this method
     * only tests+connects, it never touches SharedPreferences itself.
     *
     * Used two ways: (1) MainActivity pre-verifies a freshly-typed pair
     * directly against the broker, before ever bothering the controller
     * with it (see _submitMqttCredentials()); (2) that same call,
     * off-WiFi, is also what brings Cloud Mode up immediately with the
     * new pair rather than waiting for WiFi to return.
     *
     * @param user     Username to try.
     * @param pass     Password to try.
     * @param callback Invoked on the main thread with true/false once the
     *                 attempt resolves. May be null.
     * @returns void — connects asynchronously and reports via {@code callback}.
     */
    public void tryConnect(final String user, final String pass, final ConnectCallback callback) { // attempts a fresh session with candidate creds
        final int myGen;                                                // this attempt's generation number
        synchronized (connectLock) {                                     // bump generation under the lock, atomically
            connectGeneration++;          // supersede any attempt already in flight
            myGen = connectGeneration;                                   // capture this attempt's generation
        }
        connecting = true;                                               // mark a connect as in-flight
        final String topicD2C = TOPIC_BASE + getDeviceId() + TOPIC_D2C_SUFFIX; // topic this app subscribes to for controller->app messages
        final String cid = _clientId();                                  // stable client id for this device

        new Thread(() -> {                                                // dial the broker off the main thread
            boolean ok = false;                                           // whether this attempt succeeded
            boolean superseded = false;                                  // whether a newer attempt already took over
            // The whole dial-the-broker section is serialized on connectLock
            // (not just the bookkeeping) - see the field doc above.
            synchronized (connectLock) {                                  // only one CONNECT with this client id in flight at a time
                if (myGen != connectGeneration) {                         // a newer tryConnect() queued up while waiting for the lock
                    superseded = true;    // a newer request queued up while we waited for the lock
                } else {
                    final MqttClient staleClient = client;                // any previous live client to tear down first
                    client = null;                                        // clear the field before building a new client
                    if (staleClient != null) {                            // there was a previous session
                        try { if (staleClient.isConnected()) staleClient.disconnect(); staleClient.close(); } catch (Exception ignored) { } // best-effort teardown
                    }
                    try {
                        MqttClient localClient = new MqttClient(
                                "ssl://" + MQTT_HOST + ":" + MQTT_PORT,
                                cid, new MemoryPersistence());            // build a new client with the stable client id
                        localClient.setCallback(pahoCallback);            // wire the shared Paho callback
                        MqttConnectOptions opts = new MqttConnectOptions(); // connection options for this attempt
                        opts.setUserName(user);                           // set the candidate username
                        opts.setPassword(pass.toCharArray());             // set the candidate password
                        opts.setCleanSession(true);                       // no persisted broker-side session state
                        // Deliberately NOT opts.setAutomaticReconnect(true): Paho's
                        // automatic reconnect would redial the broker with this SAME
                        // client id, on its own internal thread, the instant a
                        // connection drops - entirely outside connectLock. Recovery
                        // after a drop goes exclusively through the supervisor's own
                        // connect() call instead, which IS routed through
                        // tryConnect()/connectLock like every other attempt.
                        opts.setConnectionTimeout(CONNECT_TO_S);          // connection timeout
                        opts.setKeepAliveInterval(KEEPALIVE_S);           // keep-alive interval

                        localClient.connect(opts);                        // dial the broker
                        localClient.subscribe(topicD2C, 0);                // subscribe to the controller->app topic
                        client = localClient;                              // publish the new client as the live one
                        ok = true;                                         // mark this attempt as successful
                        s_liveSessionUp = true;                            // mark the shared "session up" flag
                        lastConnectError = null;                           // clear any prior failure detail
                        Log.i("MQTT", "connected, subscribed " + topicD2C); // log success
                    } catch (Exception e) {                                // connect or subscribe failed
                        String detail = (e instanceof MqttException)
                                ? ("reasonCode=" + ((MqttException) e).getReasonCode() + " " + e.getMessage())
                                : (e.getClass().getSimpleName() + ": " + e.getMessage()); // format failure detail by exception type
                        lastConnectError = detail;                        // remember the failure detail for MainActivity
                        Log.e("MQTT", "connect failed: " + detail);       // log the failure
                        ok = false;                                        // mark this attempt as failed
                    }
                }
            }
            connecting = false;                                          // clear the in-flight flag regardless of outcome

            if (superseded) {
                // A newer tryConnect() queued up while we were waiting for
                // the lock - this attempt never touched the broker at all,
                // nothing to clean up. The superseding attempt owns the
                // outcome and the callback.
                return;                                                    // nothing further to report for a superseded attempt
            }

            final boolean finalOk = ok;                                   // effectively-final copy for the lambda
            Main.runOnUiThread(() -> {                                    // report the outcome on the main thread
                if (finalOk) {                                             // connect succeeded
                    cloudDownLogged = false;                                // reset the down-streak log gate
                    Main._Console(false, "☁", "{#G}CLOUD ON{##}");        // announce success in the console
                    if (DATAr != null) DATAr._confirmLive();   // flip top label to CLOUD MODE
                    // Local UDP already got the boot welcome (Main.onCreate step 8).
                    // If it didn't - starting off-WiFi / pinned CLOUD ONLY - announce
                    // over the cloud link now so the board pushes a fresh full state.
                    if (!Main._UDP_Available()) Main.DATAs.sendWelcome("mqtt connect"); // send a welcome over cloud if UDP never got one
                } else if (!cloudDownLogged) {                             // failed, and not yet logged for this down-streak
                    cloudDownLogged = true;                                 // mark this down-streak as logged
                    Main._Console(false, "☁", "{#R}CLOUD FAIL{##} (retrying quietly)"); // announce failure in the console
                }
                if (callback != null) callback.onResult(finalOk);         // notify the caller's callback, if any
            });
        }).start();                                                        // launch the connect thread
    }


    /**
     * Publishes one already-built binary v1 frame to the c2d topic on a
     * background thread. No sender-tag byte anymore - the topic split
     * itself prevents self-echo.
     *
     * @param frame Exact wire bytes (already built by DATAs/Frame.build()).
     * @returns void — publishes asynchronously; dropped silently if not connected.
     */
    public void publish(final byte[] frame) {                       // publishes one frame to the c2d topic
        final MqttClient c = client;                                    // snapshot the current client reference
        if (c == null || !c.isConnected()) {                            // no live session to publish on
            Log.e("MQTT", "PUB dropped, not connected [" + frame.length + " bytes]"); // log the dropped publish
            return;                                                       // nothing to send
        }
        final String topicC2D = TOPIC_BASE + getDeviceId() + TOPIC_C2D_SUFFIX; // topic this app publishes to for app->controller messages
        new Thread(() -> {                                                // publish off the main thread
            try {
                c.publish(topicC2D, new MqttMessage(frame));              // publish the raw frame bytes
                Log.i("MQTT_S", "PUB [" + frame.length + " bytes]");     // log the successful publish
                if (Main._MqttLogEnabled())                                // wire-level tracing toggle is on
                    Main.runOnUiThread(() -> Main._Console(false, "☁", "MQTT S [{#C}" + frame.length + " bytes{##}]")); // echo to the in-app console
            } catch (Exception e) {                                        // publish failed
                Log.e("MQTT", "PUB failed: " + e.getMessage());           // log the failure
            }
        }).start();                                                        // launch the publish thread
    }

    /**
     * Reports whether the broker session is live.
     *
     * @returns True while the broker session is live.
     */
    public boolean isConnected() {                                   // true while MQTT cloud session is live
        return client != null && client.isConnected();                 // both a client and its live connection must exist
    }

    /**
     * Disconnects and releases the client. Call from Main.onDestroy().
     * Also bumps connectGeneration so an in-flight tryConnect() (if any)
     * notices it's been superseded and backs off instead of resurrecting
     * a session right after this explicit disconnect - see tryConnect()'s
     * doc.
     *
     * @returns void — tears down the live session as a side effect.
     */
    public void disconnect() {                                       // tears down live client session
        final MqttClient c;                                             // client to disconnect, snapshotted under the lock
        synchronized (connectLock) {                                     // bump generation and clear the field atomically
            connectGeneration++;                                         // supersede any in-flight tryConnect()
            c = client;                                                   // snapshot the current client
            client = null;                                                // clear the field immediately
        }
        s_liveSessionUp = false;                                         // clear the shared "session up" flag
        if (c == null) { Log.v("MQTT", "disconnect() - no live client, no-op"); return; } // nothing to disconnect
        Log.d("MQTT", "disconnect() - tearing down live session");       // log the teardown
        new Thread(() -> {                                                // disconnect off the main thread
            try {
                if (c.isConnected()) c.disconnect();                     // graceful MQTT disconnect if still connected
                c.close();                                                 // release the client's resources
            } catch (Exception ignored) { }
        }).start();                                                        // launch the disconnect thread
    }

    // --------------------------------------------------------
    // Paho callback (renamed from `callback` to avoid shadowing the
    // ConnectCallback parameter of the same name in tryConnect())
    // --------------------------------------------------------
    private final MqttCallbackExtended pahoCallback = new MqttCallbackExtended() { // shared Paho event callback for the live client
        /**
         * Paho connect-complete callback. `reconnect` is only ever true for
         * Paho's OWN automatic reconnect, which is deliberately disabled
         * (see tryConnect()'s opts) - every real reconnect goes through
         * tryConnect() instead, which already subscribes itself before
         * handing off the client. Nothing to do here; kept only because
         * MqttCallbackExtended requires an override.
         *
         * @param reconnect True only for Paho's own automatic reconnect (disabled here).
         * @param serverURI The broker URI connected to.
         * @returns void — intentionally does nothing.
         */
        @Override
        public void connectComplete(boolean reconnect, String serverURI) { // Paho callback, no-op override
            // `reconnect` is only ever true for Paho's OWN automatic reconnect,
            // which is deliberately disabled (see tryConnect()'s opts) - every
            // real reconnect goes through tryConnect() instead, which already
            // subscribes itself before handing off the client. Nothing to do
            // here; kept only because MqttCallbackExtended requires an override.
        }

        /**
         * Paho message-arrived callback, forwarding the payload to the
         * shared binary frame parser.
         *
         * @param topic   The topic the message arrived on.
         * @param message The received message.
         * @returns void — routes the payload to {@code DATAr}.
         */
        @Override
        public void messageArrived(String topic, MqttMessage message) { // routes incoming cloud payload to DataReceive
            byte[] raw = message.getPayload();                          // raw frame bytes
            if (raw.length == 0) return;                                 // ignore empty payloads

            // No sender-tag byte to strip anymore (the c2d/d2c topic split
            // itself prevents self-echo) - hand the frame straight to the
            // shared binary parser, same one the UDP receive loop uses.
            if (Main._MqttLogEnabled())                                  // wire-level tracing toggle is on
                Main.runOnUiThread(() -> Main._Console(true, "☁", "MQTT R [{#C}" + raw.length + " bytes{##}]")); // echo to the in-app console
            if (DATAr != null) DATAr.onCloudMessage(raw, raw.length);   // marshals to UI thread itself
        }

        /**
         * Paho connection-lost callback.
         *
         * @param cause The throwable that caused the disconnect, or null.
         * @returns void — logs the loss and updates status as a side effect.
         */
        @Override
        public void connectionLost(Throwable cause) {                  // handles dropped broker connection
            Log.w("MQTT", "connection lost: " + (cause != null ? cause.getMessage() : "?")); // log the loss with its cause, if any
            s_liveSessionUp = false;                                     // clear the shared "session up" flag
            Main.runOnUiThread(() -> {                                    // update UI/status on the main thread
                if (!cloudDownLogged) {                                   // not yet logged for this down-streak
                    cloudDownLogged = true;                                // mark this down-streak as logged
                    Main._Console(false, "☁", "{#Y}CLOUD LOST{##} (retrying quietly)"); // announce the loss in the console
                }
                // Cloud dropped while off-WiFi -> drop the CLOUD MODE label.
                if (!Main._IsWifiConn())                                  // no WiFi either, so nothing else can carry telemetry
                    DATAr._setStatus(DataReceive.Status.NoWifi);          // reflect the fully-disconnected state
            });
        }

        /**
         * Paho delivery-complete callback, unused at QoS 0.
         *
         * @param token The delivery token (unused).
         * @returns void — intentionally does nothing.
         */
        @Override
        public void deliveryComplete(IMqttDeliveryToken token) { /* QoS 0 - unused */ } // Paho callback, unused (QoS 0)
    };

    // --------------------------------------------------------
    // Helpers
    // --------------------------------------------------------
    /**
     * Stable, unique client id so the broker never kicks us for a
     * duplicate and we don't pile up sessions across app restarts. Falls
     * back to a random id if ANDROID_ID is unavailable.
     *
     * "-rmk" suffix (not in the frozen original's
     * "ControlRGB-Android-&lt;id&gt;") is deliberate, not cosmetic: this
     * app shares the same package name and signing key as the frozen
     * original, so ANDROID_ID - and therefore the whole client id string
     * - is identical on any device with both installed. MQTT brokers
     * kick the older session the instant a second client connects with
     * the same id, so the two apps need distinct ids. The frozen original
     * is never getting this fix (it's untouched on purpose), so this side
     * has to be the one that changes.
     *
     * Static (not instance-private) and Context-parameterised so
     * WidgetStatusFetcher can build the IDENTICAL id from a background
     * Worker (only has an application Context, no MainActivity instance)
     * - see sharedClientId() below. Kept as a thin instance wrapper here
     * so every existing call site inside this class is unaffected.
     *
     * @returns This app's stable MQTT client id.
     */
    private String _clientId() {                                    // thin wrapper over sharedClientId()
        return sharedClientId(Main);                                    // build the id using this instance's activity context
    }

    /**
     * True while THIS app (either entry point - foreground MainActivity
     * via tryConnect(), or WidgetStatusFetcher's background fetch) holds
     * a live session under sharedClientId(). Checked ONE-DIRECTIONALLY,
     * by WidgetStatusFetcher only, before it dials the broker with the
     * shared id - tryConnect() does NOT check it back, so this doesn't
     * fully rule out a race if the app is opened at the exact moment a
     * widget refresh is already mid-connect (the widget fetch only runs
     * for a few seconds every ~30 minutes, so the window is narrow; a
     * full bidirectional lock was judged not worth the extra complexity
     * for that). What this DOES reliably prevent is the much bigger, much
     * longer-lived risk: onPause() does NOT tear the app's MQTT session
     * down (only onDestroy() does - see MainActivity), so a
     * merely-backgrounded app can hold a live session for a long time,
     * and every widget refresh in that window would otherwise re-trigger
     * the exact "duplicate client id" broker-kick this class already
     * documents fighting once before (frozen original vs this app - see
     * sharedClientId()'s doc), just between the live app and its own
     * widget this time.
     *
     * Set true right after either side lands a session, false on an
     * explicit disconnect() (either side's) or the Paho connectionLost
     * callback (MainActivity's session only - the widget's own
     * short-lived client has no equivalent async-drop path, its finally
     * block always clears the flag on the way out).
     */
    private static volatile boolean s_liveSessionUp = false;         // shared flag: does this app currently hold a live session under sharedClientId()

    /**
     * Reports whether this app's own client currently holds a live
     * session.
     *
     * @returns True while this app's OWN client (whichever side connected
     *          it) holds a live session under sharedClientId().
     */
    static boolean isLiveSessionUp() {                               // true while a shared session is live
        return s_liveSessionUp;                                         // read the shared flag
    }

    /** Package-private setters so WidgetStatusFetcher's own connect/disconnect (a separate MqttClient instance, not this class's `client` field) can keep the shared flag accurate too - see isLiveSessionUp(). */
    static void markLiveSessionUp() { s_liveSessionUp = true; }      // sets shared session flag true
    static void markLiveSessionDown() { s_liveSessionUp = false; }   // sets shared session flag false

    /**
     * Context-parameterised, static form of the client id logic - the
     * single source of truth for both MainActivity's live connection (via
     * _clientId() above) and WidgetStatusFetcher's background fetch, so
     * they present as the SAME client to the broker (see
     * isLiveSessionUp() for why that's made safe rather than a collision
     * risk).
     *
     * @param ctx Context used to resolve ANDROID_ID.
     * @returns The stable, shared MQTT client id for this device/app.
     */
    static String sharedClientId(Context ctx) {                     // builds stable MQTT client id from ANDROID_ID
        String id;                                                       // resolved device identifier
        try {
            id = Settings.Secure.getString(
                    ctx.getContentResolver(), Settings.Secure.ANDROID_ID); // read the device's ANDROID_ID
        } catch (Exception e) {
            id = null;                                                    // ANDROID_ID unavailable
        }
        if (id == null || id.isEmpty()) {                                // no usable ANDROID_ID
            id = Integer.toHexString((int) (Math.random() * 0x7FFFFFFF)); // fall back to a random hex id
        }
        return "ControlRGB-Android-rmk-" + id;                          // prefix with the app-distinguishing "-rmk" suffix
    }
}

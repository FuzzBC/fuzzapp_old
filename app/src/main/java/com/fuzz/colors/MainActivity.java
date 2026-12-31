package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        MainActivity.java
 * Description: Alias: Main. Orchestrates all subsystem classes - owns the
 *              Activity lifecycle (onCreate / onResume / onPause /
 *              onDestroy), the global UI helpers (Toast, Console,
 *              LoadingBar, layout switching, background images, shake
 *              sensor), and the Debug dialog. All real work is delegated
 *              to:
 *
 *                  DATAs – DataSend       (outgoing UDP/MQTT packets)
 *                  DATAr – DataReceive    (incoming UDP/MQTT packets)
 *                  LED   – LEDManager     (LED state & UI)
 *                  SET   – SettingsManager (settings state & UI)
 *                  STS   – StatusManager  (system status & sensors)
 *
 *              Instantiation order in onCreate():
 *                  1. setContentView
 *                  2. _Init_Global()  <- binds Main's own views
 *                  3. DATAs = new DataSend(this)
 *                  4. STS  = new StatusManager(this, null, null, DATAs)  <- LED/SET injected later
 *                  5. SET  = new SettingsManager(this, DATAs, STS)
 *                  6. LED  = new LEDManager(this, DATAs, STS, SET)
 *                  7. STS.setDependencies(LED, SET)  <- complete circular injection
 *                  8. SET.init()  <- must come before LED.init() (LED reads SET)
 *                  9. LED.init()
 *                 10. STS.init()
 *                 11. DATAr = new DataReceive(this, LED, SET, STS)
 *                 12. DATAr.init()         <- open socket
 *                 13. DATAs.setSocket(DATAr.getSocket())
 *                 14. DATAr.setup()        <- start receive loop
 *                 15. DATAs.sendWelcome()  <- handshake
 *
 *              Reconnect resync:
 *                  onResume() calls DATAr.reconnect() whenever the socket
 *                  was lost (WiFi drop, app backgrounded long enough to be
 *                  torn down, etc.). Right after, _ResyncDeviceState()
 *                  re-sends sendGetColor(), sendSetting(-1, …) and
 *                  sendSelectLed(…) so the app's local LED/settings/
 *                  selection state is realigned with the Arduino instead
 *                  of silently staying stale. sendWelcome() is NOT
 *                  repeated - the Arduino re-learns the sender's IP/port
 *                  per packet, so the one-time onCreate() handshake is
 *                  enough.
 *
 *              Binary v1 wire protocol summary (see 01_PROTOCOL.md for the
 *              authoritative opcode table - this list is a quick human
 *              reference, not the wire format itself):
 *                ── Telemetry received from Arduino ────────────────────
 *                TELEM_BRIGHTNESS       LED brightness
 *                TELEM_COLOR_SYNC       LED colour(s) (index + R G B)
 *                TELEM_DUAL_COLOR       Dual colour (Left + Right)
 *                TELEM_MAX_BRIGHTNESS   Max brightness
 *                TELEM_LED_SELECTION    LED selected bitmask
 *                TELEM_SETTINGS         Settings (index + value)
 *                TELEM_STATUS           Status packet (all fields)
 *                TELEM_LUX              Lux + average
 *                TELEM_LOG_LINE         Term log line (level, source, seq, text)
 *                TELEM_IDENTITY         Boot session, protocol version, firmware
 *                TELEM_TEST_MODE        Active test mode (0 = none)
 *                TELEM_DIFFUSER_STATE   Diffuser mode / strip status / effect
 *                TELEM_COUNTDOWNS       TV off, motion off, ambient, dif idle (s)
 *                TELEM_LINK_QUALITY     |RSSI| dBm, WiFi state, RTC state
 *                TELEM_EPOCH            Device epoch (0 = never synced)
 *                TELEM_LUX_FACTOR       Lux adaptation factor, percent
 *                TELEM_FAULTS           Fault bitmask (see DataReceive.FAULT_*)
 *                TELEM_EEPROM_RESULT    EEPROM write completed
 *
 *                ── Commands sent to Arduino ────────────────────────────
 *                LED_SET_BRIGHTNESS, LED_GET_COLOR, LED_SET_COLOR,
 *                LED_GET_DUAL_COLOR, LED_SET_DUAL_COLOR (shake variant too),
 *                LED_SET_SELECTION, SETTINGS_READ_ALL, SETTINGS_WRITE,
 *                DIAG_HEALTH, SET_AMBIENT_MODE, LED_SET_ENABLE, HELLO,
 *                SET_TEST_MODE
 *
 *              Short aliases used in comments across all files:
 *                Main  = MainActivity   (this file)
 *                DATAs = DataSend
 *                DATAr = DataReceive
 *                LED   = LEDManager
 *                SET   = SettingsManager
 *                STS   = StatusManager
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.animation.Animator;                                    // base animator type used by AnimatorListenerAdapter
import android.animation.AnimatorListenerAdapter;                     // no-op adapter for animator lifecycle callbacks
import android.animation.ArgbEvaluator;                               // interpolates between two ARGB colors
import android.animation.Keyframe;                                    // named animation keyframes for the neon-flicker effect
import android.animation.ObjectAnimator;                              // animates a named property on a target view
import android.animation.PropertyValuesHolder;                        // bundles keyframes for ObjectAnimator
import android.animation.ValueAnimator;                               // generic value animator (color drift, scanline, etc.)
import android.content.Context;                                       // Android context, used for system services
import android.content.Intent;                                        // launches other activities/system pickers
import android.content.SharedPreferences;                             // persisted key/value app preferences
import android.content.pm.PackageManager;                             // (imported, package install permission checks elsewhere)
import android.provider.Settings;                                     // system settings intents (install-unknown-apps screen)
import android.graphics.Color;                                        // color math (HSV conversion, ARGB channel extraction)
import android.graphics.Typeface;                                     // bold/plain typeface constants for buttons/labels
import android.graphics.drawable.GradientDrawable;                    // rounded rect backgrounds for buttons/popups
import android.hardware.Sensor;                                       // accelerometer sensor type constant
import android.hardware.SensorEvent;                                  // raw sensor event payload
import android.hardware.SensorEventListener;                          // interface this Activity implements for shake detection
import android.hardware.SensorManager;                                // registers/unregisters sensor listeners
import android.net.ConnectivityManager;                               // queries the active network (WiFi check)
import android.net.Network;                                           // handle to the active network
import android.net.NetworkCapabilities;                               // transport type flags (WiFi vs cellular)
import android.net.Uri;                                               // URIs for SAF folder picker and GIF files
import android.os.Build;                                              // SDK version gating (API level checks)
import android.os.Bundle;                                             // Activity saved-instance-state bundle
import android.os.Handler;                                            // posts delayed/looped Runnables on the main looper
import android.os.Looper;                                             // main looper reference for Handlers
import android.util.Log;                                              // diagnostic logging
import android.view.LayoutInflater;                                   // inflates dialog/popup XML layouts
import android.annotation.SuppressLint;                               // suppresses lint warnings on touch-listener click handling
import android.view.MotionEvent;                                      // raw touch event constants for drag handling
import android.view.View;                                             // base view type used throughout
import android.view.ViewConfiguration;                                // touch-slop constant for drag-vs-tap detection
import android.view.animation.AccelerateDecelerateInterpolator;       // ease-in/ease-out animation curve
import android.view.animation.AlphaAnimation;                         // simple fade animation for the toast
import android.view.animation.DecelerateInterpolator;                 // ease-out curve for page slide transitions
import android.view.ViewGroup;                                        // generic view container type
import android.widget.BaseAdapter;                                    // base adapter for the debug grid
import android.widget.Button;                                         // footer nav buttons, debug buttons
import android.widget.FrameLayout;                                    // scanline track container
import android.widget.GridView;                                       // debug-item grid widget
import android.widget.LinearLayout;                                   // generic vertical/horizontal layout container
import android.widget.ScrollView;                                     // scrollable wrapper for the log-flags popup
import android.widget.TextView;                                       // text labels throughout

import androidx.activity.result.ActivityResultLauncher;               // modern replacement for startActivityForResult
import androidx.activity.result.contract.ActivityResultContracts;     // standard activity-result contracts
import androidx.annotation.Nullable;                                  // nullability annotation
import androidx.appcompat.app.AlertDialog;                            // dialog builder used for debug/credentials popups
import androidx.appcompat.app.AppCompatActivity;                      // base Activity class this extends
import androidx.constraintlayout.widget.ConstraintLayout;             // page layout containers (LAY_SET/LEDS/CONSOLE/TELNET)
import android.widget.ImageView;                                      // WiFi/Arduino status icons
import androidx.annotation.NonNull;                                   // non-null annotation
import androidx.core.content.ContextCompat;                           // theme-safe color/resource lookups
import androidx.documentfile.provider.DocumentFile;                   // SAF-backed file handles for background GIFs
import androidx.recyclerview.widget.LinearLayoutManager;              // layout manager for console/telnet RecyclerViews
import androidx.recyclerview.widget.RecyclerView;                     // console + telnet log lists

import com.wang.avi.AVLoadingIndicatorView;                            // animated loading spinner widget

import java.io.IOException;                                           // thrown by GIF decode failures
import java.util.ArrayList;                                           // background image list, issue list backing
import java.util.List;                                                // generic list type used throughout
import java.util.Random;                                              // random dual-color pair generation

import pl.droidsonroids.gif.GifDrawable;                              // decodes/plays the background GIF
import pl.droidsonroids.gif.GifImageView;                             // view that hosts the background GifDrawable


public class MainActivity extends AppCompatActivity implements SensorEventListener { // orchestrates every subsystem + owns the Activity lifecycle

    /* ====================================================== */
    /*  Subsystem instances  (the 5 classes)                  */
    /* ====================================================== */

    /**
     * DATAs – DataSend
     * Handles all outgoing UDP packets to the Arduino.
     * Created first because all other classes depend on it for sending.
     */
    public DataSend DATAs;                                             // outgoing command layer

    /**
     * DATAr – DataReceive
     * Owns the DatagramSocket and runs the background receive loop.
     * Parses every incoming packet and dispatches to LED / SET / STS.
     */
    public DataReceive DATAr;                                          // incoming packet layer

    /**
     * LED – LEDManager
     * All LED state (colours, selection, dual-colour list) and
     * the LED section of the UI.
     */
    public LEDManager LED;                                             // LED state + UI manager

    /**
     * SET – SettingsManager
     * All 40 setting definitions, SeekBars, background picker,
     * TestMode, Default/EnableDisable buttons.
     */
    public SettingsManager SET;                                        // settings state + UI manager

    /**
     * STS – StatusManager
     * TV/Motion/Ambilight/AmbientMode state, temperature, humidity,
     * lux, and their animated indicators.
     */
    public StatusManager STS;                                          // system status + sensor manager

    /**
     * Launches the SAF folder-tree picker for the background GIF folder.
     * Replaces the old startActivityForResult(intent, 100) + onActivityResult
     * pair (deprecated) - registered as a field initializer since
     * ActivityResultLauncher must be registered before the activity reaches
     * STARTED, and field initializers run at construction time, well before
     * onCreate(). Call _openBackgroundFolderPicker() to use it - see
     * BackgroundPopup's "CHOOSE FOLDER" button and SettingsManager's
     * background-label long-press, the two entry points that used to build
     * this same intent independently.
     */
    private final ActivityResultLauncher<Intent> bgFolderPickerLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),
                    this::_onBackgroundFolderPicked);                  // register the folder-picker launcher at construction time

    /**
     * Handles the result of the SAF folder-tree picker. Pulled out of the
     * field initializer above (rather than inlined as a lambda body)
     * because it touches bgImageList, which is declared later in the
     * class - Java disallows a field initializer referencing an instance
     * field that hasn't been declared yet ("illegal forward reference"),
     * even though this only actually runs long after construction.
     *
     * @param result Activity result carrying the chosen tree URI, or a
     *               cancel/failure with no data.
     * @returns void — persists the chosen folder and reloads it as a side effect.
     */
    private void _onBackgroundFolderPicked(androidx.activity.result.ActivityResult result) { // persists + loads the chosen background folder
        if (result.getResultCode() != RESULT_OK || result.getData() == null) return; // bail if the picker was cancelled or returned nothing
        Uri treeUri = result.getData().getData();                      // extract the chosen tree URI
        if (treeUri == null) return;                                   // nothing selected

        // Keep permission across reboots
        getContentResolver().takePersistableUriPermission(treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION);                // persist read access to this URI across reboots

        // Persist the chosen directory URI
        getSharedPreferences("FuZz_Background", MODE_PRIVATE).edit()
                .putString("BG_DIR", treeUri.toString())
                .apply();                                                // save the folder URI for next launch

        // Load GIFs from the new directory
        _LoadBackgroundImages();                                       // rebuild the GIF list from the new folder

        _Toast("FOUND " + bgImageList.size() + " GIF'S");              // confirm to the user how many GIFs were found
    }

    /**
     * Opens the SAF folder-tree picker for choosing the background GIF folder.
     *
     * @returns void — launches the system folder picker as a side effect.
     */
    public void _openBackgroundFolderPicker() {                       // opens the SAF folder-tree picker
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);  // build the folder-picker intent
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);       // request persistable read access
        bgFolderPickerLauncher.launch(intent);                         // launch the picker
    }

    /* ====================================================== */
    /*  Layout views  (owned by Main)                         */
    /* ====================================================== */

    /** The tab layouts – only one is VISIBLE at a time */
    ConstraintLayout LAY_SET, LAY_LEDS, LAY_CONSOLE, LAY_TELNET;       // the four top-level page layouts

    /**
     * Left-to-right swipe order of the pages:
     *   TELNET (leftmost, only while telnetEnabled) – TERM – LEDS (default) – SET.
     * Rebuilt by _RebuildNavPages() whenever the TELNET toggle flips.
     */
    private ConstraintLayout[] NAV_PAGES;                              // ordered array of the currently-navigable pages

    /** Index into NAV_PAGES of the page currently on screen (default = LEDS) */
    private int navPageIndex = 1;                                      // current page index, defaults to LEDS

    /** Dual telnet console (App/R4 top + Diffuser bottom) - owns TelnetLayout. */
    public TelnetConsole TELNET;                                       // dual-pane telnet console manager

    /** Floating-window launcher button for the telnet console (shown when ON). */
    private View telnetFab;                                            // floating launcher button for the telnet window

    /** TELNET debug toggle state - persisted in FuZz_Telnet prefs. */
    private boolean telnetEnabled = false;                             // Diffuser telnet pane enabled flag
    /** MQTT wire-level trace toggle (Debug dialog grid) -- shows every broker publish/receive in the console. */
    private boolean mqttLogEnabled = false;                            // MQTT wire-trace logging flag
    /** Last-sent SmartTV remote-telnet-enable state (Debug dialog grid) - SET_TELNET_ENABLE, flashed OFF, no EEPROM. */
    private boolean smarttvTelnetOn = false;                           // SmartTV telnet pane enabled flag
    /** SmartTV debug toggle - enables detailed logging for SmartTV diffuser relay operations.
     *  Set to true to enable SmartTV-specific debug logs in UDPReceive.java for troubleshooting
     *  communication between Android app, SmartTV, and Diffuser. */
    public static boolean smartTvDebugEnabled = false;                 // static SmartTV relay debug-log flag

    /** Last TELEM_DEBUG_FLAGS masks received from the SmartTV (bit i = SET.SET_DebugFlagModule[i]'s tier is live), all-off until the first reply. */
    private int debugNormalMask = 0;                                   // cached normal-tier debug-flags bitmask
    private int debugVerboseMask = 0;                                  // cached verbose-tier debug-flags bitmask
    /** Row checkbox pairs of the currently-open LOG FLAGS popup, index-parallel to SET.SET_DebugFlagModule - null while the popup is closed. Let applyDebugFlags() live-refresh it without re-querying. */
    /** Row index-parallel to SET.SET_DebugFlagModule - each entry is {offSegment, normSegment, verbSegment} for that module's popup row, or null while the popup is closed. See _showDebugFlagsPopup(). */
    private TextView[][] debugFlagsSegments;                           // live segmented-control refs for the open LOG FLAGS popup

    /** Active tab in the debug dialog's grid - one of the 4 SET_DebugFlagGroup ids (0-3) or DEBUG_TAB_TOOLS. Reset to the first tab every time the dialog opens; not persisted. */
    private int debugActiveTab = 0;                                    // currently-selected debug-dialog tab, index into DEBUG_TAB_NAME

    /** Clear the debug console */
    Button BTN_ClearConsole;                                           // clears the console button

    /** Opens the Debug dialog (Term tab) */
    Button BTN_Debug;                                                  // opens the debug grid dialog

    /** TERM / LEDS / SET footer nav buttons, index-matched to NAV_PAGES - see _updatePageButtonStates(). */
    private Button[] PAGE_NAV_BTNS;                                    // footer page-nav buttons array

    /** Opens the Dual Color popup - footer button, left of the page-nav group. */
    private Button BTN_DualColorOpen;                                  // opens the dual-color popup

    /** Background of BTN_DualColorOpen - colours driven live by dualColorCycleAnim, see _startDualColorButtonCycle(). */
    private DualColorPillDrawable dualColorBtnBg;                      // live-animated dual-color pill background

    /** Drives BTN_DualColorOpen's endless slow colour drift - see _startDualColorButtonCycle(). */
    private ValueAnimator dualColorCycleAnim;                          // endless color-drift animator

    /** Term console list - chronological (oldest -> newest), bottom-append. */
    public RecyclerView RV_Console;                                    // term console RecyclerView

    /** Backing adapter for RV_Console - owns line storage + colour parsing. */
    private ConsoleAdapter consoleAdapter;                             // console log adapter

    /** True once the user drags the console away from the bottom; see the
     *  RV_Console scroll listener in onCreate() and _TermAppend() below. */
    private boolean termUserScrolledAway = false;                      // true once the user manually scrolls the console
    private UpdateInstaller updateInstaller;                           // lazily-created APK download/install helper

    /**
     * Seq of the last framed log packet, for loss detection. UDP gives no
     * ordering guarantee, so a jump of more than 1 means datagrams died in
     * flight and a gap marker is printed in their place. -1 until the first
     * packet arrives (and after a reconnect, where a jump is expected).
     */
    private int lastLogSeq = -1;                                       // last seen log-packet sequence number

    /** Connection status / Arduino IP:port label (neon flicker / scanline animated - see _NeonFlickerON()/_ScanlineON()) */
    public TextView TEXT_ConnectInfo;                                  // connection status label

    /** Scanline container (shown only while NOT connected) + its sliding fill bar - see _ScanlineON()/_ScanlineOFF() */
    public FrameLayout LAY_ConnectScanline;                            // scanline track container
    public View VIEW_ConnectScanlineFill;                              // scanline sliding fill bar

    /** Top-left link indicator: Arduino board icon + WiFi signal-strength icon. */
    public ImageView IMG_ArdIcon, IMG_WifiIcon;                        // Arduino/WiFi status icons

    /** Supply voltage/current pill, left of the Arduino/WiFi badge (TERM tab) - set by DATAr._recvPower() */
    public final SupplyGraphPopup SupplyGraph = new SupplyGraphPopup(this); // live graph, opened by a tap on the pill
    public TextView TEXT_PowerInfo;                                    // supply voltage/current label
    private int powerMv = 0, powerMa = 0, powerStatus = -1;            // last supply reading, status: -1 = nothing from the board, 0 = no sensor, 1 = ok, 2 = over range

    /** Animated loading spinner (AVLoadingIndicatorView library) */
    AVLoadingIndicatorView AVLoading;                                  // loading spinner widget

    /**
     * Handler that auto-hides the loading spinner after 10 s
     * if no response has been received.
     */
    Handler AVLoading_Handler = new Handler(Looper.getMainLooper());   // handler for the loading-spinner auto-hide timeout

    /** Animated toast overlay layout */
    ConstraintLayout LAY_TOAST;                                        // toast overlay container

    /** Toast message text label */
    TextView TEXT_ToastView;                                           // toast message label

    /** True while a toast is currently showing (prevents overlap) */
    boolean ToastVisible = false;                                      // true while a toast is currently visible

    /** Handler that auto-hides the toast after 2.5 s */
    Handler ToastHandler = new Handler(Looper.getMainLooper());        // handler for the toast auto-hide timeout

    /** Animator driving the neon-flicker alpha/glow effect on TEXT_ConnectInfo while connected */
    ObjectAnimator ConnectNeonAnimator;                                // neon-flicker animator

    /** Animator sliding VIEW_ConnectScanlineFill back and forth while NOT connected */
    ValueAnimator ConnectScanlineAnimator;                             // scanline slide animator

    /* ====================================================== */
    /*  Background image state  (shared with SET)             */
    /* ====================================================== */

    /** All .gif files found in the selected background directory */
    public List<DocumentFile> bgImageList;                             // list of background GIF files found

    /**
     * File name of the currently displayed background GIF.
     * Compared by SET to avoid reloading the same image.
     */
    public String bgImageSet = "";                                     // filename of the currently displayed GIF

    /** True once bgImageList has been successfully populated */
    public Boolean bgImagesLoaded = false;                             // true once bgImageList is successfully populated

    /* ====================================================== */
    /*  Shake sensor  (owned by Main)                         */
    /* ====================================================== */

    /** Android sensor service */
    private SensorManager SHAKE_SensManager;                           // Android sensor service handle

    /** Accelerometer sensor */
    private Sensor SHAKE_Accelerometer;                                // accelerometer sensor handle

    /**
     * Minimum acceleration magnitude (m/s²) above Earth gravity
     * needed to trigger a shake event.
     */
    private static final float SHAKE_Threshold = 30.0f;                // shake-trigger acceleration threshold

    /** Timestamp of the last accepted shake (prevents rapid re-trigger) */
    private long SHAKE_LastTime = 0;                                   // timestamp of the last accepted shake

    /* ====================================================== */
    /*  Activity lifecycle                                    */
    /* ====================================================== */

    /** Cloud transport (HiveMQ MQTT over TLS). Only connected while it's actually needed - see _connectTransport(). */
    public MqttTransport MQTT;                                         // cloud MQTT transport instance

    /* ------------------------------------------------------ */
    /*  MQTT credential provisioning (see _promptMqttCredentials()) */
    /* ------------------------------------------------------ */
    /** True while the credentials dialog is on screen - guards against a second popup stacking from a rapid supervisor retick. */
    private boolean mqttCredDialogShowing = false;                     // true while the MQTT credentials dialog is open
    /**
     * Username/password entered (or cached, for a force-resend) but not yet
     * confirmed-verified by the controller. Set by _submitMqttCredentials(),
     * cleared once its ACK callback resolves OK. Held here so a pair typed in
     * while off-WiFi survives until local UDP comes back (see
     * _pushPendingMqttCredentialsIfDue()).
     */
    private String pendingMqttUser = null;                             // username awaiting controller verification
    private String pendingMqttPass = null;                             // password awaiting controller verification
    /** Timestamp of the last push attempt (successful or not) - throttles retries. */
    private long   pendingMqttPushAt = 0;                              // timestamp of the last credential push attempt
    /** Minimum gap between automatic pending-credential push attempts. */
    private static final long MQTTCRED_PUSH_RETRY_MS = 20000;          // minimum gap between automatic credential push retries
    /**
     * How long to wait, once the phone's own MQTT connect succeeds off-WiFi,
     * for the controller to answer over the cloud link before reporting "no
     * reply yet" - see _submitMqttCredentials()'s off-WiFi branch. Needs to
     * cover a full cmdConnected() resync burst, not just one packet.
     */
    private static final long MQTTCRED_CLOUD_PROBE_MS = 6000;          // wait window for controller's cloud reply after off-WiFi credential push

    /**
     * How long local UDP gets to answer the welcome before falling back to
     * MQTT. Only one transport is ever active at a time - see _connectTransport().
     */
    private static final long UDP_FALLBACK_MS = 4000;   // first fall-to-cloud delay after a fresh welcome
    private static final long SUPERVISE_MS    = 5000;   // supervisor re-evaluation cadence

    /** Marshals the always-on transport supervisor (automatic local <-> cloud switching). */
    private final Handler transportHandler = new Handler(Looper.getMainLooper()); // handler driving the transport supervisor loop

    /** Last transport we resynced on: 0 = none, 1 = local UDP, 2 = cloud MQTT. */
    private int lastActiveTransport = 0;                               // last transport a resync was performed on

    /**
     * Persistent supervisor: re-selects the transport from live reachability and
     * reschedules itself. There is no manual local/cloud choice — the link is
     * chosen and switched automatically (see _superviseTransport()).
     */
    private final Runnable transportSupervisor = new Runnable() {      // self-rescheduling transport-supervision loop
        @Override public void run() {                                   // runs one supervision tick
            _superviseTransport();                                       // re-evaluate and possibly switch transport
            transportHandler.postDelayed(this, SUPERVISE_MS);            // reschedule the next tick
        }
    };

    /** True once the boot-time "connecting..." spinner has been dismissed by a real confirmation. */
    private boolean bootLoadingCleared = false;                        // true once the boot spinner has been dismissed

    /**
     * Activity entry point - constructs every subsystem in dependency
     * order, opens the UDP socket, restores persisted UI state, and kicks
     * off the update check. See this file's header for the full
     * instantiation order.
     *
     * @param savedInstanceState Standard Android saved-instance bundle, unused here.
     * @returns void — builds the entire app's runtime state as a side effect.
     */
    @Override
    protected void onCreate(Bundle savedInstanceState) {               // Activity entry point, builds every subsystem
        super.onCreate(savedInstanceState); // Call Activity superclass onCreate
        setContentView(R.layout.activity_main); // Inflate main layout view

        // ── 1. Bind Main's own views ─────────────────────────
        _Init_Global(); // Bind UI elements and internal variables

        // ── 2. Construct subsystems (order matters) ──────────
        // DATAs must exist before STS / SET / LED so they can call send methods
        DATAs = new DataSend(this); // Instantiate UDP sending manager

        // STS needs DATAs for sendAmbientMode; LED and SET injected later
        STS  = new StatusManager(this, null, null, DATAs); // Instantiate status manager

        // SET needs DATAs and STS
        SET  = new SettingsManager(this, DATAs, STS); // Instantiate settings manager

        // LED needs DATAs, STS, SET
        LED  = new LEDManager(this, DATAs, STS, SET); // Instantiate LED manager

        // Now inject LED and SET back into STS to complete the graph
        STS.setDependencies(LED, SET); // Resolve circular dependency references

        // ── 3. Initialise subsystem views & listeners ────────
        SET.init();   // must be before LED (LED reads SET for HB dual value) // Init settings views
        LED.init(); // Init LED control views
        STS.init(); // Init status display views

        // ── 4. Show loading bar while connecting ─────────────
        _LoadingBar(true); // Display loading indicator

        // ── 5. Show LED layout by default, unless the widget's last ──
        //      background refresh failed AND hasn't been shown yet - then
        //      open straight into TERM instead of a normal-looking LED
        //      panel, so a stuck/offline board isn't silently hidden behind
        //      the usual UI. "Mark as read": once shown (below, after
        //      DATAr.setup()), KEY_LAST_FETCH_ERROR_ACKED goes true, so
        //      reopening the app with nothing new to report just goes to
        //      LEDS as normal - WidgetUpdateWorker clears the ack flag again
        //      the moment a FRESH failure happens (see its doWork()).
        SharedPreferences widgetPrefs = getSharedPreferences(WidgetScheduling.PREFS_NAME, MODE_PRIVATE); // open the widget-scheduling prefs
        boolean widgetFetchFailed = widgetPrefs.getBoolean(WidgetScheduling.KEY_LAST_FETCH_FAILED, false); // read whether the last widget fetch failed
        boolean widgetErrorAcked  = widgetPrefs.getBoolean(WidgetScheduling.KEY_LAST_FETCH_ERROR_ACKED, false); // read whether that failure was already shown
        boolean showWidgetError   = widgetFetchFailed && !widgetErrorAcked; // true only for a fresh, unacknowledged failure
        _SetLayout(showWidgetError ? LAY_CONSOLE : LAY_LEDS); // Switch active view layout to LED panel

        // ── 6. Load background GIF ───────────────────────────
        _InitBackgroundImages(); // Render background graphics/animations

        // ── 7. Open UDP socket and start receive loop ────────
        DATAr = new DataReceive(this, LED, SET, STS); // Instantiate UDP receiver listener
        DATAr.init();                          // open DatagramSocket // Bind network socket
        DATAs.setSocket(DATAr.getSocket());     // share socket with DATAs // Provide active socket to sender
        DATAr.setSender(DATAs);                 // route "#SSR" command ACKs back to DATAs // Register back-reference
        DATAr.setup();                         // clear console + start loop // Reset receive state machine

        // Must come AFTER DATAr.setup() (it clears the console) - prints the
        // widget's last background-refresh failure reason right into TERM,
        // which step 5 above already switched to. WidgetUpdateWorker sets
        // both prefs together (see its doWork()) whenever WidgetStatusFetcher.
        // fetch() came back null; cleared on the next fetch that succeeds.
        if (showWidgetError) {                                          // a fresh widget-fetch failure needs surfacing
            String detail = widgetPrefs.getString(WidgetScheduling.KEY_LAST_FETCH_ERROR_DETAIL, "unknown failure"); // read the failure detail string
            _Console(false, "⚠", "{#R}WIDGET REFRESH FAILED{##}: " + detail); // print the failure to the console
            widgetPrefs.edit().putBoolean(WidgetScheduling.KEY_LAST_FETCH_ERROR_ACKED, true).apply(); // mark this failure as acknowledged
            _maybeRequestBatteryExemption(detail);                       // address the likely root cause: OEM background-network throttling
        }

        // ── 8. Initialize MQTT Instance ──────────────────────
        MQTT = new MqttTransport(this, DATAr); // Instantiate MQTT fallback transport
        // NOTE: _connectTransport() removed from here because onResume() executes right after onCreate()!

        // ── 8b. Restore telnet console panes if left ON ───────
        // Independent per pane - either, both, or neither may have been on.
        // SmartTV's own server has no EEPROM persistence (resets to OFF on
        // a firmware reboot), but the app restarting doesn't imply the
        // board did too - reconnecting here is harmless either way, same
        // as the Diffuser pane already did: a genuinely-gone server just
        // shows RETRY… until "TV TELNET" is armed again.
        if (telnetEnabled) TELNET.setEnabled(true);                    // restore the Diffuser telnet pane if it was left on
        if (smarttvTelnetOn) TELNET.setSmartTvEnabled(true);           // restore the SmartTV telnet pane if it was left on
        _UpdateTelnetPaneVisibility();                                 // sync pane visibility to the restored flags

        // ── 9. Welcome toast ──────────────────────────────────
        _Toast("~ ~ FuZz Show ~ ~"); // Display initial startup toast notification

        // ── 10. Register accelerometer ────────────────────────
        SHAKE_SensManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE); // Fetch system hardware sensor manager
        if (SHAKE_SensManager != null) { // Verify hardware availability
            SHAKE_Accelerometer = SHAKE_SensManager
                    .getDefaultSensor(Sensor.TYPE_ACCELEROMETER); // Acquire default accelerometer sensor
        } // End sensor retrieval check

        // ── 11. Check for a newer app version ─────────────────
        _CheckForUpdate(); // Silent unless a newer release is found
    }

    /* ====================================================== */
    /*  In-app update check (GitHub Releases)                 */
    /* ====================================================== */

    /**
     * Fire-and-forget check against the public releases repo. Only surfaces
     * a dialog when a strictly newer versionCode is found; stays silent on
     * "up to date" or network/parse errors (logged only) so it never nags
     * on a flaky connection.
     *
     * @returns void — may show an update dialog as a side effect.
     */
    private void _CheckForUpdate() {                                  // checks GitHub Releases for a newer app version
        UpdateChecker.check(this, new UpdateChecker.Callback() {        // fire-and-forget check against the releases repo
            @Override
            public void onUpdateAvailable(String tagName, int versionCode, String apkUrl, String releaseNotes) { // called when a newer release is found
                // Matches app/build.gradle's own versionName formula
                // (versionMajor + "." + versionCode, zero-padded to 3 digits,
                // versionMajor from BuildConfig - see build.gradle's
                // buildConfigField) so what's shown here is the same number
                // the user would see in the system app-info screen after
                // installing it - not the raw GitHub tag, which is just an
                // internal build counter.
                String displayVersion = BuildConfig.VERSION_MAJOR + "." + String.format(java.util.Locale.US, "%03d", versionCode); // format the display version string
                _ShowUpdateDialog(displayVersion, apkUrl, tagName, releaseNotes); // surface the update-available popup
            }

            @Override
            public void onUpToDate() {                                  // called when already on the latest version
                // nothing to do
            }

            @Override
            public void onError(String message) {                       // called on a network/parse failure
                Log.w("UpdateChecker", "update check failed: " + message); // log the failure only, never nag the user
            }
        });
    }

    /**
     * Shows the "update available" popup with a download callback.
     *
     * @param displayVersion User-facing "1.XXX" version string.
     * @param apkUrl         Direct download URL for the new APK.
     * @param tagName        Raw GitHub release tag.
     * @param releaseNotes   Release notes body text.
     * @returns void — shows the popup as a side effect.
     */
    private void _ShowUpdateDialog(String displayVersion, String apkUrl, String tagName, String releaseNotes) { // shows the update-available popup
        new UpdatePopup(this).showAvailable(getWindow().getDecorView(), displayVersion, releaseNotes,
                () -> _StartUpdateDownload(apkUrl, displayVersion, tagName)); // wire the "Update" button to start the download
    }

    /**
     * "What's new" - shows the bundled CHANGELOG.md (assets/CHANGELOG.md,
     * copied in from the repo root at build time; see AGENTS.md for the
     * rule on keeping it updated). Tapped from the "V: 1.XXX" label.
     *
     * @returns void — shows the changelog popup as a side effect.
     */
    private void _ShowChangelog() {                                   // shows the bundled CHANGELOG.md in a popup
        String text;                                                    // decoded changelog text, or null on failure
        try (java.io.InputStream in = getAssets().open("CHANGELOG.md")) { // open the bundled changelog asset
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(); // accumulator for the raw bytes
            byte[] buf = new byte[4096];                                 // read buffer
            int n;                                                       // bytes read in this chunk
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);      // read the whole file into the buffer
            text = out.toString("UTF-8");                               // decode as UTF-8
        } catch (java.io.IOException e) {                               // asset missing or unreadable
            text = null;                                                 // fall back to null, handled by the popup
        }
        new UpdatePopup(this).showChangelog(getWindow().getDecorView(), text); // show the changelog popup
    }

    /**
     * Kicks off the APK download behind a live progress card (percent, size,
     * speed, Cancel). On API 26+, installing from a downloaded file requires
     * the user to have granted "install unknown apps" for this app first -
     * if not granted, sends them straight to that settings screen instead of
     * downloading (they can just tap Update again after).
     *
     * @param apkUrl          Direct download URL for the new APK.
     * @param displayVersion  User-facing "1.XXX" string shown in the popups.
     * @param tagName         Raw GitHub tag (e.g. "v2") - only used for the
     *                        downloaded file's name, not shown to the user.
     * @returns void — starts the download as a side effect.
     */
    private void _StartUpdateDownload(String apkUrl, String displayVersion, String tagName) { // downloads and installs the new APK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !getPackageManager().canRequestPackageInstalls()) {  // API 26+ requires the install-unknown-apps grant
            _Toast("Allow \"install unknown apps\" for FuZz LED, then tap Update again"); // tell the user what to do
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())));         // send them to the grant screen
            return;                                                      // stop here, they'll retry after granting
        }

        if (updateInstaller == null) updateInstaller = new UpdateInstaller(this); // lazily create the installer helper
        UpdatePopup progressPopup = new UpdatePopup(this);              // build the progress popup
        UpdatePopup.Handle handle = progressPopup.showProgress(getWindow().getDecorView(), displayVersion,
                () -> {                                                   // Cancel button callback
                    updateInstaller.cancel();                              // cancel the in-flight download
                    _Toast("Update cancelled");                            // confirm cancellation to the user
                });

        updateInstaller.download(apkUrl, tagName, new UpdateInstaller.ProgressListener() { // start the download with progress callbacks
            @Override
            public void onProgress(int percent, long downloaded, long total, double speedBps) { // periodic progress update
                if (percent < 0) {                                        // indeterminate phase (size unknown yet)
                    handle.setStatus(_humanBytes(downloaded) + " downloaded..."); // show bytes-only status
                } else {                                                   // determinate phase
                    handle.setProgress(percent, downloaded, total, speedBps); // show percent/size/speed
                }
            }

            @Override
            public void onComplete() {                                  // download finished, install triggered
                progressPopup.dismiss();                                  // close the progress popup
            }

            @Override
            public void onFailed(String reason) {                       // download failed
                progressPopup.dismiss();                                  // close the progress popup
                _Toast("Update download failed: " + reason);             // tell the user why
            }
        });
    }

    /**
     * Formats a byte count as a short human-readable string.
     *
     * @param bytes Byte count to format.
     * @returns Formatted string, e.g. "512 B", "12 KB", "3.4 MB".
     */
    private String _humanBytes(long bytes) {                          // formats a byte count as a short human-readable string
        if (bytes < 1024) return bytes + " B";                          // plain byte count under 1 KB
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0); // KB with no decimal
        return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0)); // MB with one decimal
    }

    /**
     * Single entry point for (re)establishing the link. Binds the local socket
     * (when on WiFi), probes the board over UDP directly, and starts the
     * always-on supervisor which handles the actual local/cloud selection and
     * any later failover/recovery. Called from onResume().
     *
     * @param callerContext Identifies the calling context, currently unused beyond documentation.
     * @returns void — (re)establishes the transport link as a side effect.
     */
    private void _connectTransport(String callerContext) {           // (re)establishes the transport link
        transportHandler.removeCallbacks(transportSupervisor);   // restart cleanly
        lastActiveTransport = 0;                                 // force a resync on the first live transport

        if (_IsWifiConn()) {                                            // WiFi is connected
            if (!DATAr.isSocketOpen()) {                          // (re)bind the receive socket
                DATAr.reconnect();                                       // reopen the UDP socket
                DATAs.setSocket(DATAr.getSocket());                     // share the fresh socket with DATAs
            }
            DATAr.startReceiving();                                     // (re)start the receive loop
            DATAs.sendWelcomeUdpDirect();                         // probe local first (never routed to cloud)
            DATAr.markUdpProbe();                                 // arm the first-contact grace
            _pushPendingMqttCredentialsIfDue();                   // WiFi's back - flush any credentials typed in while off it
        } else {                                                        // not on WiFi
            _connectMqttOrPrompt();                              // off WiFi -> straight to cloud (or prompt if unprovisioned)
        }

        _refreshTransportStatus();                                     // push the correct status label immediately
        // First evaluation after the grace window, then every SUPERVISE_MS.
        transportHandler.postDelayed(transportSupervisor, UDP_FALLBACK_MS); // arm the supervisor loop
    }

    /**
     * Always-on transport brain. Re-selects local UDP vs cloud MQTT purely from
     * live reachability — no manual mode:
     *   • off WiFi          -> cloud.
     *   • WiFi + UDP live    -> local (the board's UDP replies keep it live).
     *   • WiFi + UDP silent  -> ensure cloud is up AND keep probing the LAN with
     *                           a direct UDP welcome, so the link auto-promotes
     *                           back to local the moment the board is reachable.
     * On any local<->cloud transition it re-pushes app-only state (LED selection,
     * which the board can't re-derive) and resets the console seq for the fresh
     * run. MQTT.connect() and the probe are both idempotent/harmless when unused.
     *
     * @returns void — may switch the active transport as a side effect.
     */
    private void _superviseTransport() {                             // re-evaluates and possibly switches the active transport
        final int active;                                              // transport selected by this tick: 0 none, 1 local, 2 cloud

        if (!_IsWifiConn()) {                                           // no WiFi at all
            _connectMqttOrPrompt();                                     // fall over to cloud
            active = _MqttConnected() ? 2 : 0;                          // report cloud only if actually connected
        } else if (DATAr.isUdpAvailable()) {                           // WiFi + local UDP proven live
            active = 1;                                          // local proven live
            _pushPendingMqttCredentialsIfDue();                   // WiFi+UDP live - flush any pending credentials
        } else {                                                        // WiFi but local UDP silent
            _connectMqttOrPrompt();                             // fall over to cloud (or prompt if unprovisioned)
            // Probe the LAN, but do NOT arm the grace here: while on cloud,
            // availability must flip back to local ONLY on a real UDP reply
            // (lastUdpRxTime), never merely because we just sent a probe -
            // otherwise isUdpAvailable() would read true most of the time and
            // route commands into a dead socket. One probe reaches the board
            // if it's reachable; its reply lands on the socket and promotes us.
            if (DATAr.isSocketOpen()) DATAs.sendWelcomeUdpDirect();    // probe the LAN once per tick
            active = _MqttConnected() ? 2 : 0;                          // report cloud only if actually connected
        }

        if (active != 0 && active != lastActiveTransport) {            // a real transport just became active and it's a change
            lastActiveTransport = active;                                // remember the new active transport
            _ConsoleResetSeq();                                 // new transport -> fresh seq run
            _ResyncDeviceState();                               // re-push app-only state over the now-active link
        }

        _refreshTransportStatus();                                     // keep the status label in sync every tick
    }

    /* ====================================================== */
    /*  MQTT credential provisioning (Cloud Mode)              */
    /*  No username/password is ever hardcoded (see             */
    /*  MqttTransport class doc). This section owns: popping    */
    /*  the dialog when cloud mode is needed and nothing is      */
    /*  saved, pushing a candidate pair to the controller for    */
    /*  live verification (DataSend.sendMqttCredentials()),      */
    /*  and the 5-second-hold force-resend gesture.               */
    /* ====================================================== */

    /**
     * Connect MQTT if credentials are already saved; otherwise pop the
     * dialog (unless one is already showing, a pair is already pending a
     * push/ACK, or the user already dismissed this prompt once -
     * MQTT.isPromptDeclined() - since that means "leave me alone", not "ask
     * again in 5 seconds". The 5-second-hold gesture is the only way back in
     * after a decline; it clears the flag itself.
     *
     * Called by: _connectTransport()/_superviseTransport(), in place of a
     * bare MQTT.connect(), everywhere cloud mode is attempted.
     *
     * @returns void — connects MQTT or prompts for credentials as a side effect.
     */
    private void _connectMqttOrPrompt() {                            // connects MQTT if credentials exist, else prompts
        if (MQTT == null) return;                                       // MQTT not yet constructed
        if (MQTT.hasCredentials()) { MQTT.connect(); return; }         // already have a pair - just connect
        if (pendingMqttUser != null) return;              // already awaiting push/ACK - _submitMqttCredentials() owns retrying that
        if (MQTT.isPromptDeclined()) return;               // user already said "not now" - don't nag
        if (!mqttCredDialogShowing) _promptMqttCredentials(null, null, null); // pop the dialog if not already open
    }

    /**
     * If a credential pair is waiting (typed in - or queued for a force
     * resend - while local UDP wasn't reachable), push it now that it is.
     * Throttled by MQTTCRED_PUSH_RETRY_MS so a flaky link never hammers the
     * controller with repeat verify attempts (each one is a real blocking
     * MQTT connect() on the firmware side, not a cheap no-op).
     *
     * Called by: _connectTransport()/_superviseTransport(), everywhere WiFi
     * + local UDP is confirmed live.
     *
     * @returns void — pushes pending credentials as a side effect.
     */
    private void _pushPendingMqttCredentialsIfDue() {                // pushes a pending credential pair once WiFi is back
        if (pendingMqttUser == null) return;                           // nothing pending
        if (System.currentTimeMillis() - pendingMqttPushAt < MQTTCRED_PUSH_RETRY_MS) return; // still within the retry throttle window
        _submitMqttCredentials(pendingMqttUser, pendingMqttPass, false);  // silent - background retry, never nag with a popup
    }

    /**
     * Pop the MQTT username/password dialog. Shown when cloud mode is needed
     * and nothing is saved yet, or again if the controller rejects a pushed
     * pair (APP_ACK_UNAUTHORIZED) - in which case the rejected values are
     * pre-filled with an error hint rather than making the user retype them.
     *
     * @param prefillUser  Username to pre-fill, or null for blank.
     * @param prefillPass  Password to pre-fill, or null for blank.
     * @param errorHint    Extra red line above the fields, or null for none.
     *
     * Called by: _connectMqttOrPrompt() (first-time prompt) and
     * _submitMqttCredentials()'s ACK callback (re-prompt on rejection).
     *
     * @returns void — shows the credentials dialog as a side effect.
     */
    private void _promptMqttCredentials(final String prefillUser, final String prefillPass, final String errorHint) { // shows the MQTT credentials entry dialog
        if (mqttCredDialogShowing) return;                              // don't stack a second dialog
        mqttCredDialogShowing = true;                                   // mark the dialog as open

        int pad = (int) (20 * getResources().getDisplayMetrics().density); // dp-scaled padding
        android.widget.LinearLayout layout = new android.widget.LinearLayout(this); // dialog body container
        layout.setOrientation(android.widget.LinearLayout.VERTICAL);   // stack fields vertically
        layout.setPadding(pad, pad, pad, pad);                          // apply uniform padding

        if (errorHint != null) {                                        // an error hint was supplied (re-prompt case)
            TextView err = new TextView(this);                           // error hint label
            err.setText(errorHint);                                      // set the hint text
            err.setTextColor(ThemeManager.getColor(this, R.color.status_off_red)); // tint it red
            err.setPadding(0, 0, 0, pad / 2);                            // space it from the field below
            layout.addView(err);                                         // add it to the dialog body
        }

        final android.widget.EditText userField = new android.widget.EditText(this); // username input field
        userField.setHint("MQTT username");                             // placeholder hint
        // VISIBLE_PASSWORD (not plain TYPE_CLASS_TEXT) - broker usernames are
        // case-sensitive technical strings, not natural-language words, and
        // plain text input lets the keyboard silently auto-capitalize the
        // first letter or offer autocorrect substitutions - either one
        // quietly turns a correct username into a wrong one.
        userField.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD); // disable autocap/autocorrect on the username field
        if (prefillUser != null) userField.setText(prefillUser);        // pre-fill on a re-prompt
        layout.addView(userField);                                      // add the username field

        android.widget.LinearLayout passRow = new android.widget.LinearLayout(this); // password field + show/hide button row
        passRow.setOrientation(android.widget.LinearLayout.HORIZONTAL); // lay them out side by side
        passRow.setGravity(android.view.Gravity.CENTER_VERTICAL);      // vertically center the row's children

        final android.widget.EditText passField = new android.widget.EditText(this); // password input field
        passField.setHint("MQTT password");                             // placeholder hint
        final int passHiddenType = android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD;  // masked input type
        final int passVisibleType = android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD; // plain-text input type
        passField.setInputType(passHiddenType);                         // start masked
        if (prefillPass != null) passField.setText(prefillPass);        // pre-fill on a re-prompt
        passField.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)); // expand to fill the row
        passRow.addView(passField);                                     // add the password field

        // Plain toggle button, not a password-manager-style icon - this is a
        // debug/troubleshooting aid (verify exactly what's typed/cached
        // matches the firmware's credential, character for character), not
        // a general login form.
        final android.widget.Button showPassBtn = new android.widget.Button(this); // SHOW/HIDE toggle button
        showPassBtn.setText("SHOW");                                    // initial label
        showPassBtn.setOnClickListener(v -> {                           // toggles masked/plain-text display
            boolean nowHidden = passField.getInputType() == passHiddenType; // check current masked state
            passField.setInputType(nowHidden ? passVisibleType : passHiddenType); // flip the input type
            passField.setSelection(passField.getText().length());   // typeface swap resets cursor otherwise
            showPassBtn.setText(nowHidden ? "HIDE" : "SHOW");           // flip the button label
        });
        passRow.addView(showPassBtn);                                   // add the toggle button

        layout.addView(passRow);                                        // add the password row to the dialog body

        AlertDialog.Builder builder = new AlertDialog.Builder(this);   // dialog builder
        builder.setTitle("Cloud Mode Login");                          // dialog title
        builder.setMessage("Enter the MQTT broker credentials for this device. " +
                "They're verified live against the broker before being saved."); // explanatory message
        builder.setView(layout);                                        // attach the field layout
        builder.setPositiveButton("Save", (dialog, which) -> {         // Save button handler
            // Trim BOTH - a stray leading/trailing space from the keyboard's
            // autocomplete/autocapitalize is a far more likely cause of "this
            // exact pair fails" than an intentional space in a broker credential.
            String user = userField.getText().toString().trim();        // read + trim the username
            String pass = passField.getText().toString().trim();        // read + trim the password
            mqttCredDialogShowing = false;                               // mark the dialog as closed
            if (MQTT != null) MQTT.setPromptDeclined(false);   // actively engaging - cancel any standing "leave me alone"
            if (user.isEmpty() || pass.isEmpty()) {                     // require both fields
                _promptMqttCredentials(user, pass, "Username and password are both required"); // re-open with an error hint
                return;                                                   // don't submit an incomplete pair
            }
            _submitMqttCredentials(user, pass, true);   // interactive - reopen with an error hint if the broker rejects it
        });
        builder.setNegativeButton("Not now", (dialog, which) -> {      // "Not now" button handler
            mqttCredDialogShowing = false;                               // mark the dialog as closed
            // Permanently stop the automatic prompt (_connectMqttOrPrompt())
            // from popping this again - an explicit decline means "leave me
            // alone", not "ask me again in 5 seconds". The only way back in
            // is the deliberate 5-second-hold gesture, which clears this.
            if (MQTT != null) MQTT.setPromptDeclined(true);             // remember the decline
        });
        builder.setOnCancelListener(dialog -> {                        // back-button/outside-tap cancel handler
            mqttCredDialogShowing = false;                               // mark the dialog as closed
            if (MQTT != null) MQTT.setPromptDeclined(true);             // treat a cancel the same as "Not now"
        });
        builder.show();                                                  // display the dialog
    }

    /**
     * Verify + apply a username/password pair - from either the credentials
     * dialog's Save button, an automatic pending push
     * (_pushPendingMqttCredentialsIfDue()), or the 5-second force-resend
     * gesture.
     *
     * Two-stage, in order:
     *   1. The APP verifies the pair itself first, connecting straight to
     *      the broker with it (MqttTransport.tryConnect()) - faster
     *      feedback than waiting on the controller's own round trip, and
     *      the controller is never bothered with an obviously-bad pair.
     *   2. Only once that succeeds:
     *        - on WiFi (local UDP live)  -> hand it to the controller too,
     *          so its own EEPROM copy gets verified + saved independently.
     *        - off WiFi                  -> nothing to hand it to locally,
     *          so Cloud Mode is brought up with it immediately instead of
     *          waiting for WiFi to return, then this checks whether the
     *          controller itself answers over that link within
     *          MQTTCRED_CLOUD_PROBE_MS - confirming these credentials
     *          actually reach THIS controller, not just some broker
     *          session. If it stays silent, pendingMqttUser/Pass are left
     *          set so the pair still gets pushed over local UDP the next
     *          time WiFi comes back (covers first-time setup while away
     *          from home - the controller can only ever LEARN a new pair
     *          over that local link).
     *
     * @param user             Username to verify + (on success) cache.
     * @param pass             Password to verify + (on success) cache.
     * @param reopenOnFailure  True for a call the user just triggered directly
     *                         (dialog Save, force-resend gesture) - failure
     *                         re-prompts them right away since they're already
     *                         looking at the app. False for the silent
     *                         background retry (_pushPendingMqttCredentialsIfDue(),
     *                         every ~20s) - MUST stay false there, or a still-bad
     *                         saved pair pops the dialog back up every cycle
     *                         forever, even after the user dismissed it.
     * @returns void — verifies and applies the credential pair as a side effect.
     */
    private void _submitMqttCredentials(final String user, final String pass, final boolean reopenOnFailure) { // verifies + applies an MQTT credential pair
        pendingMqttUser = user;                                         // remember as pending until confirmed
        pendingMqttPass = pass;                                         // remember as pending until confirmed

        if (MQTT == null) return;                                       // MQTT not yet constructed

        _Console(false, "☁", "MQTT CRED -> checking with broker...");  // log the verification attempt
        MQTT.tryConnect(user, pass, brokerOk -> {                       // verify directly against the broker first
            if (!brokerOk) {                                             // the phone itself couldn't connect with this pair
                // lastConnectError distinguishes an actual auth rejection
                // from a network/TLS/timeout failure that used to show the
                // exact same generic "Rejected by broker" hint either way.
                String detail = MQTT.lastConnectError;                   // specific failure detail, if any
                String hint = (detail != null) ? ("Connect failed - " + detail) : "Rejected by broker - check username/password"; // build the user-facing hint
                _Toast("MQTT connect failed - see dialog for details"); // brief toast
                _Console(false, "☁", "{#R}MQTT CRED FAILED{##} " + (detail != null ? detail : "rejected by broker")); // log the failure
                if (reopenOnFailure) {                                   // interactive call - re-prompt immediately
                    _promptMqttCredentials(user, pass, hint);             // reopen the dialog with the hint
                } else {                                                  // background retry - stay silent
                    _Console(false, "☁", "{#R}MQTT CRED FAILED{##} (will retry later)"); // log that it'll retry later
                }
                return;                                                   // stop here, broker rejected the pair
            }

            // Broker accepted these from the phone's side.
            if (_UDP_Available()) {                                     // on WiFi - hand off to the controller too
                // On WiFi - hand off to the controller so its own EEPROM
                // copy gets verified + saved too, independent of the phone's.
                pendingMqttPushAt = System.currentTimeMillis();          // record the push attempt time
                _Console(false, "►►", "MQTT CRED -> verifying with controller..."); // log the controller-side verify attempt
                DATAs.sendMqttCredentials(user, pass, result -> {        // send + wait for the controller's ACK result
                    if (result == 0) {                                    // controller verified and saved it
                        pendingMqttUser = null;                            // clear pending state
                        pendingMqttPass = null;                            // clear pending state
                        MQTT.setCredentials(user, pass);                  // cache the confirmed pair
                        _Toast("MQTT credentials verified");              // confirm to the user
                        _Console(false, "☁", "{#G}MQTT CRED OK{##}");    // log success
                    } else if (result == 7) {                             // controller couldn't verify with the broker
                        // The broker just accepted this pair for the phone, so
                        // this isn't a bad-password case - most likely the
                        // controller itself can't reach the broker right now.
                        _Toast("Controller couldn't verify with the broker"); // tell the user
                        if (reopenOnFailure) {                             // interactive call - re-prompt
                            _promptMqttCredentials(user, pass,
                                    "Broker accepted this pair, but the controller couldn't - check its network"); // reopen with the specific hint
                        } else {                                           // background retry - stay silent
                            _Console(false, "☁", "{#R}CONTROLLER REJECTED MQTT CRED{##} (will retry later)"); // log that it'll retry later
                        }
                    } else if (reopenOnFailure) {                        // any other failure result, interactive call
                        _promptMqttCredentials(user, pass, "Send failed - try again"); // reopen with a generic hint
                    }
                });
            } else {                                                     // off WiFi - bring up cloud mode with this pair now
                // Off WiFi - nothing to push to locally, so use Cloud Mode
                // with this pair right now (tryConnect() above already made
                // it the live session) instead of waiting for WiFi to return.
                MQTT.setCredentials(user, pass);                        // cache the pair and adopt it as the live session
                _Console(false, "☁", "{#G}CLOUD ON{##} - waiting for controller..."); // log that cloud mode is up, awaiting the controller
                transportHandler.postDelayed(() -> {                    // give the controller time to answer over cloud
                    if (DATAr.isMqttArduinoAlive()) {                    // controller answered within the probe window
                        pendingMqttUser = null;                           // clear pending state
                        pendingMqttPass = null;                           // clear pending state
                        _Toast("Cloud Mode connected");                   // confirm to the user
                        _Console(false, "☁", "{#G}CONTROLLER ANSWERED{##} over cloud"); // log success
                    } else {                                              // no reply yet within the probe window
                        _Toast("Connected to broker, but the controller hasn't answered yet"); // tell the user
                        _Console(false, "☁", "{#Y}NO REPLY FROM CONTROLLER{##} yet - will keep trying"); // log the pending state
                        // pendingMqttUser/Pass stay set: _pushPendingMqttCredentialsIfDue()
                        // pushes this pair over local UDP the next time WiFi is
                        // back, in case the controller never had it cached at all.
                    }
                }, MQTTCRED_CLOUD_PROBE_MS);                             // wait the configured probe window
            }
        });
    }

    /**
     * Resumes the Activity: (re)establishes the transport, re-arms the
     * home-screen widget refresh job as a safety net, registers the shake
     * sensor listener, and schedules the startup-issues check.
     *
     * @returns void — resumes all runtime activity as a side effect.
     */
    @Override
    protected void onResume() {                                       // resumes transport, sensors, and startup checks
        super.onResume(); // Trigger base Activity onResume handler

        // Single call handles cold start, resume from background, and transport selection
        _connectTransport("onResume"); // Execute connection sequence cleanly once

        // Second safety net for the home-screen widgets' periodic refresh job: onEnabled()
        // only fires once, when a widget is first placed, so if the OS ever silently drops
        // that WorkManager job (Doze, OEM battery managers, "unused apps" hibernation) it
        // never gets re-armed until the widget is removed and re-added. Re-affirming here
        // is idempotent (KEEP policy) and cheap, and only actually schedules anything when
        // a FuZz widget instance is currently placed on a home screen.
        WidgetScheduling.ensureIfAnyPlaced(this);                       // re-arm the widget refresh job if any widget is placed

        // Register shake sensor listener
        if (SHAKE_Accelerometer != null) { // Check accelerometer hardware reference
            SHAKE_SensManager.registerListener(
                    this, SHAKE_Accelerometer, SensorManager.SENSOR_DELAY_UI); // Attach motion listener
        } // End accelerometer registration

        // Re-check for startup issues (refill needed / active faults) on every
        // single resume, not just the first - see _checkStartupIssues()'s doc
        // for why this deliberately does NOT self-suppress after the first
        // showing. STARTUP_ISSUES_CHECK_DELAY_MS is a fallback guess, not the
        // real signal - _NotifyStartupRelevantDataArrived() (called from
        // DataReceive._recvFaults()) fires the real check the moment fault
        // data actually lands, since a cold start's one-time WiFi/socket
        // setup can easily outlast a fixed delay tuned for a warm resume.
        // Without the reactive path, a slow cold start meant this fired
        // against default/zeroed fault data and nothing ever corrected it -
        // the very case a first-open fault popup most needs to catch.
        transportHandler.removeCallbacks(startupIssuesCheck);          // clear any stale pending check
        _startupCheckPending = true;                                    // arm the one-shot-per-resume flag
        transportHandler.postDelayed(startupIssuesCheck, STARTUP_ISSUES_CHECK_DELAY_MS); // schedule the fallback check
    }

    private static final long STARTUP_ISSUES_CHECK_DELAY_MS = 2500;    // fallback delay before checking startup issues

    /** One-shot per resume - consumed by whichever fires first, the fallback delay or the reactive nudge below. */
    private boolean _startupCheckPending = false;                      // true while a startup-issues check is still owed

    private final Runnable startupIssuesCheck = this::_checkStartupIssues; // Runnable wrapper for the fallback-delay check

    /**
     * Called by DataReceive._recvFaults() the moment a fresh fault mask
     * actually arrives. One-shot per resume (see _startupCheckPending) so
     * later in-session fault changes don't retrigger the popup outside its
     * normal re-check-on-resume cadence - this exists purely to give the
     * very first post-connect check a real data-arrival signal instead of
     * only the STARTUP_ISSUES_CHECK_DELAY_MS guess above.
     *
     * @returns void — may trigger the startup-issues check as a side effect.
     */
    public void _NotifyStartupRelevantDataArrived() {                  // reactive trigger for the startup-issues check
        if (!_startupCheckPending) return;                              // already consumed this resume - ignore
        _startupCheckPending = false;                                   // consume the one-shot flag
        transportHandler.removeCallbacks(startupIssuesCheck);          // cancel the now-unneeded fallback timer
        _checkStartupIssues();                                          // run the check immediately with fresh data
    }

    /**
     * Builds the current issue list (diffuser refill + active faults) and
     * shows StartupIssuesPopup if - and only if - something's actually
     * wrong. Deliberately re-runs on every onResume() rather than only the
     * first time the app is opened: the user wants this surfaced every time
     * they open the app while the underlying condition is still true, not
     * just once and then silently suppressed.
     *
     * @returns void — may show the startup-issues popup as a side effect.
     */
    private void _checkStartupIssues() {                              // builds and shows the startup-issues popup if needed
        List<StartupIssuesPopup.Issue> issues = new ArrayList<>();     // accumulator for detected issues

        boolean outOfWater = (STS.currentDiffuser == StatusManager.STS_Diffuser.NO_WATER); // diffuser is completely out of water
        boolean lowRefill = !outOfWater && STS.diffuserRefillPercent >= 0 && STS.diffuserRefillPercent <= 20; // diffuser is running low
        if (outOfWater) {                                                // out of water takes priority
            issues.add(new StartupIssuesPopup.Issue("Diffuser needs refill",
                    "Out of water - refill now", R.color.status_off_red)); // add the out-of-water issue card
        } else if (lowRefill) {                                          // otherwise flag a low-but-not-empty refill
            issues.add(new StartupIssuesPopup.Issue("Diffuser needs refill",
                    "Running low (" + STS.diffuserRefillPercent + "%) - refill soon", R.color.status_ready_yellow)); // add the low-refill issue card
        }

        int faults = (DATAr != null) ? DATAr.faults : 0;               // current fault bitmask, or 0 if DATAr not ready
        if ((faults & DataReceive.FAULT_WIFI) != 0) {                  // WiFi instability fault set
            issues.add(new StartupIssuesPopup.Issue("WiFi unstable",
                    "Reconnecting to the network", R.color.status_off_red)); // add the WiFi issue card
        }
        if ((faults & DataReceive.FAULT_NTP) != 0) {                   // NTP sync fault set
            issues.add(new StartupIssuesPopup.Issue("Clock not synced",
                    "Time sync with NTP failed", R.color.status_ready_yellow)); // add the clock issue card
        }
        if ((faults & DataReceive.FAULT_EEPROM) != 0) {                // EEPROM write-verify fault set
            issues.add(new StartupIssuesPopup.Issue("Settings save failed",
                    "Last EEPROM write did not verify", R.color.status_off_red)); // add the EEPROM issue card
        }
        if ((faults & DataReceive.FAULT_EEPROM_BOOT) != 0) {           // EEPROM boot-check fault set
            issues.add(new StartupIssuesPopup.Issue("Settings reset on boot",
                    "EEPROM check failed - some settings may have reverted", R.color.status_off_red)); // add the boot-reset issue card
        }
        if ((faults & DataReceive.FAULT_BME) != 0) {                   // climate sensor fault set
            issues.add(new StartupIssuesPopup.Issue("Climate sensor error",
                    "Temperature/humidity unavailable", R.color.status_ready_yellow)); // add the climate-sensor issue card
        }
        if ((faults & DataReceive.FAULT_DIF_NORESP) != 0) {            // diffuser not responding fault set
            issues.add(new StartupIssuesPopup.Issue("Diffuser not responding",
                    "Check its power and connection", R.color.status_off_red)); // add the diffuser-comms issue card
        }
        if ((faults & DataReceive.FAULT_MQTT) != 0) {                  // MQTT unreachable fault set
            issues.add(new StartupIssuesPopup.Issue("Cloud connection unreachable",
                    "Remote control may be delayed", R.color.status_ready_yellow)); // add the cloud-connectivity issue card
        }
        // FAULT_DIF_NOWATER intentionally excluded - it's the same signal
        // already covered by the diffuser-refill card above (outOfWater).

        if (!issues.isEmpty()) {                                        // at least one real issue was found
            new StartupIssuesPopup(this).show(getWindow().getDecorView(), issues); // show the issues popup
        }
    }

    /**
     * Re-establishes app/device agreement after a reconnect (WiFi drop,
     * app backgrounded long enough to lose the socket, etc.).
     *
     * Mirrors the per-page refreshes _NavigateToPage() normally sends on
     * first visit to LEDS / SET - bundled here since after a reconnect
     * every locally-held value (colours, settings, selection) may be
     * stale relative to the Arduino, regardless of which page is on
     * screen.
     *
     * A welcome ('Z') IS re-sent on every onResume() (see above): the board
     * now suspends and stops all traffic when an app goes silent, so it must be
     * re-announced to wake it and trigger its own full push. This method still
     * re-pushes the app-only state the board can't re-derive on its own.
     *
     * LED_Selected[] is local-only (the Arduino has no concept of
     * "selected"), so it must be re-pushed rather than re-requested.
     *
     * @returns void — re-pushes app-only state to the controller as a side effect.
     */
    private void _ResyncDeviceState() {                               // re-pushes app-only state after a reconnect
        DATAs.sendGetColor();                                           // re-request LED colors
        DATAs.sendSetting(-1, SET.SET_Info, SET.SET_TOTAL);            // re-request all settings
        DATAs.sendSelectLed(LED.LED_Selected, LED.LED_TOTAL);          // re-push the local LED selection (board can't re-derive it)
    }

    /**
     * Pauses the Activity: stops the transport supervisor, cancels the
     * pending startup-issues check, stops the receive loop, and
     * unregisters the shake sensor.
     *
     * @returns void — suspends background activity as a side effect.
     */
    @Override
    protected void onPause() {                                        // suspends background activity while backgrounded
        super.onPause();
        transportHandler.removeCallbacks(transportSupervisor);   // stop auto-switching while backgrounded
        transportHandler.removeCallbacks(startupIssuesCheck);    // don't pop up after we've already left
        SupplyGraph.close();                                            // it gets no readings in the background
        DATAr.stopReceiving();                                          // stop the UDP receive loop
        SHAKE_SensManager.unregisterListener(this);                    // unregister the shake sensor listener
    }

    /**
     * Tears down the Activity: stops the supervisor, closes the socket,
     * shuts down the send worker, disconnects MQTT, closes the telnet
     * panes, unregisters the update-installer receiver, and cancels every
     * long-lived animator.
     *
     * @returns void — releases every subsystem's resources as a side effect.
     */
    @Override
    protected void onDestroy() {                                      // releases every subsystem's resources
        super.onDestroy();
        transportHandler.removeCallbacks(transportSupervisor);         // stop the supervisor loop
        DATAr.destroy();                                                // close the UDP socket and stop the receiver
        DATAs.shutdown();                                               // stop the send-worker executor
        if (MQTT != null) MQTT.disconnect();                           // disconnect the MQTT session
        if (TELNET != null) {                                           // telnet console was constructed
            TELNET.setEnabled(false);          // close Diffuser pane's socket/thread
            TELNET.setSmartTvEnabled(false);   // close SmartTV pane's socket/thread
        }
        if (updateInstaller != null) updateInstaller.unregister();     // unregister the download-complete receiver
        if (dualColorCycleAnim != null) dualColorCycleAnim.cancel();   // stop the dual-color button drift animator
        if (navStrokeRunAnim != null) navStrokeRunAnim.cancel();       // stop the nav-button marching-dash animator
        if (LED != null) LED.stopAllAnimations();  // HBFx's Handler loop + the LED-select pulse animator - see stopAllAnimations() doc
    }

    /* ====================================================== */
    /*  Sensor events  (shake detection)                      */
    /* ====================================================== */

    /**
     * Shake detection.
     * When a large enough acceleration is detected while the LED layout
     * is visible, a random dual colour is sent to the Arduino and the
     * random-button palette is refreshed.
     *
     * @param event  Raw sensor event from the accelerometer.
     * @returns void — may send a random dual-color command as a side effect.
     */
    @Override
    public void onSensorChanged(SensorEvent event) {                  // detects a shake gesture and fires a random dual color
        if (event.sensor.getType() != Sensor.TYPE_ACCELEROMETER) return; // ignore non-accelerometer sensors

        float x = event.values[0];                                     // X-axis acceleration
        float y = event.values[1];                                     // Y-axis acceleration
        float z = event.values[2];                                     // Z-axis acceleration

        // Acceleration magnitude minus Earth's gravity
        float acc = (float) Math.sqrt(x*x + y*y + z*z)
                    - SensorManager.GRAVITY_EARTH;                      // net acceleration above resting gravity

        if (acc > SHAKE_Threshold && LAY_LEDS.getVisibility() == View.VISIBLE) { // strong enough shake while the LEDS page is showing
            long now = System.currentTimeMillis();                      // current timestamp
            if (now - SHAKE_LastTime > 1000) { // debounce: 1 shake per second
                SHAKE_LastTime = now;                                    // record this shake's timestamp

                // Decode current random colour pair
                String randHex = LED.getRandDualColorHex();             // fetch the pre-generated random dual-color hex string
                int[] rgbL = _HexToRgb(randHex.substring(0, 6));        // decode the left color's RGB
                int[] rgbR = _HexToRgb(randHex.substring(6, 12));       // decode the right color's RGB

                // Send shake dual colour
                DATAs.sendShakeDualColor(
                        rgbL[LED._R], rgbL[LED._G], rgbL[LED._B],
                        rgbR[LED._R], rgbR[LED._G], rgbR[LED._B]);       // send the shake-triggered dual color command

                _Toast("[SHAKE RANDOM DUAL COLOR]");                    // confirm to the user

                // Pre-generate the next random colour
                LED.reloadRandDualColor();                              // roll a fresh random pair for next time
                LED._deselectAll();                                     // clear the LED selection

                // Bracketed "r,g,b" triplet - see LEDManager's SAVE DUAL COLOR
                // handler for why (ConsoleAdapter._chipColors() auto-swatches
                // this exact shape; three separately-tinted numbers don't).
                _Console(false, "►►",
                        "SHAKE RANDOM DUAL COLOR ["
                        + rgbL[LED._R] + "," + rgbL[LED._G] + "," + rgbL[LED._B]
                        + "] -- ["
                        + rgbR[LED._R] + "," + rgbR[LED._G] + "," + rgbR[LED._B] + "]"); // log the sent colors
            }
        }
    }

    /**
     * Required by SensorEventListener; unused here.
     *
     * @param sensor   Sensor whose accuracy changed.
     * @param accuracy New accuracy level.
     * @returns void — no action taken.
     */
    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {      // required override, intentionally unused
        // No action needed
    }

    /* ====================================================== */
    /*  INIT – Main's own views                               */
    /* ====================================================== */

    /**
     * Bind every view that belongs to Main (layouts, console controls,
     * toast, loading bar, connection label) and set up their listeners.
     *
     * Must be called in onCreate() BEFORE subsystem initialisation.
     *
     * @returns void — binds every Main-owned view and listener as a side effect.
     */
    public void _Init_Global() {                                      // binds every Main-owned view and listener
        // Layouts
        LAY_SET     = findViewById(R.id.SetLayout);                    // bind the SET page layout
        LAY_LEDS    = findViewById(R.id.ColorLayout);                  // bind the LEDS page layout
        LAY_CONSOLE = findViewById(R.id.ConsoleLayout);                // bind the TERM/console page layout
        LAY_TELNET  = findViewById(R.id.TelnetLayout);                 // bind the floating telnet window layout

        // Telnet console: SmartTV pane (top) + Diffuser pane (bottom) -
        // restore persisted toggles below, once both panes exist.
        RecyclerView rvTelSmartTv = findViewById(R.id._recyclertelnet_smarttv); // bind the SmartTV telnet log list
        rvTelSmartTv.setLayoutManager(new LinearLayoutManager(this));  // give it a linear layout manager
        RecyclerView rvTelDif = findViewById(R.id._recyclertelnet_dif); // bind the Diffuser telnet log list
        rvTelDif.setLayoutManager(new LinearLayoutManager(this));      // give it a linear layout manager
        TELNET = new TelnetConsole(this,
                rvTelSmartTv, findViewById(R.id._telnet_smarttv_status),
                rvTelDif, findViewById(R.id._telnet_dif_status));       // construct the dual-pane telnet console manager
        telnetEnabled = getSharedPreferences("FuZz_Telnet", MODE_PRIVATE)
                .getBoolean("ENABLED", false);                          // restore the Diffuser telnet toggle state
        mqttLogEnabled = getSharedPreferences("FuZz_MqttLog", MODE_PRIVATE)
                .getBoolean("ENABLED", false);                          // restore the MQTT wire-log toggle state
        smarttvTelnetOn = getSharedPreferences("FuZz_SmartTvTelnet", MODE_PRIVATE)
                .getBoolean("ENABLED", false);                          // restore the SmartTV telnet toggle state

        // Telnet floating window: launcher button + close + drag-to-move
        telnetFab = findViewById(R.id._telnet_fab);                    // bind the floating launcher button
        findViewById(R.id._telnet_close).setOnClickListener(v -> _ShowTelnetWindow(false)); // wire the close button
        _MakeTelnetWindowDraggable();                                   // enable drag-to-move on the telnet window
        _MakeFabMovable();                                              // enable drag-to-move (and tap-to-toggle) on the launcher
        telnetFab.setVisibility((telnetEnabled || smarttvTelnetOn) ? View.VISIBLE : View.GONE); // show the launcher only if a pane is on

        // Page order: TERM – LEDS (default) – SET, navigated via the bottom-right buttons
        _RebuildNavPages();                                             // build the initial NAV_PAGES array
        _Init_PageButtons();                                            // wire the footer nav + dual-color buttons

        // Loading spinner
        AVLoading = findViewById(R.id.LoadingBar);                     // bind the loading spinner

        // Connection status label + top-left Arduino / WiFi-signal indicator
        TEXT_ConnectInfo       = findViewById(R.id._connectinfo);      // bind the connection status label
        LAY_ConnectScanline    = findViewById(R.id._connectinfo_scanline); // bind the scanline track
        VIEW_ConnectScanlineFill = findViewById(R.id._connectinfo_scanline_fill); // bind the scanline fill bar
        IMG_ArdIcon      = findViewById(R.id._ard_icon);               // bind the Arduino status icon
        IMG_WifiIcon     = findViewById(R.id._wifi_icon);              // bind the WiFi signal-strength icon
        updateWifiSignal(0, 0);   // start greyed-out until the first 'w' packet
        TEXT_PowerInfo   = findViewById(R.id._power_info);             // bind the supply voltage/current pill
        refreshPowerInfo();                                             // show dashes until the first reading
        TEXT_PowerInfo.setOnClickListener(SupplyGraph::show);           // tap: live supply graph

        // Long-press the status label to force a fresh reconnect attempt
        // (same sequence as onResume()/a cold start), for when the link is
        // stuck (e.g. CLOUD - NO REPLY) and the user wants to retry now
        // rather than wait for the next supervisor tick.
        TEXT_ConnectInfo.setOnLongClickListener(v -> {                 // long-press: force an immediate reconnect
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); // haptic confirmation
            _Toast("Retrying connection...");                          // tell the user
            _connectTransport("manual retry");                         // re-run the connect sequence now
            return true;                                                // consume the long-press event
        });

        // Hold the same label for 5 full seconds -> MQTT credential action,
        // independent of the ~500ms long-click above (both can fire off one
        // long hold - that's fine, they do unrelated things). A plain
        // OnLongClickListener can't be reused for this: it only fires once at
        // the OS's short default timeout, so the longer hold needs its own
        // down/up timer via setOnTouchListener. Returning false lets the
        // touch event keep flowing to the view's normal handling, so the
        // existing long-click still fires normally.
        //   - credentials already saved -> force re-send/re-verify them
        //     (re-syncs EEPROM if the controller was ever reflashed/reset).
        //   - nothing saved yet -> pop the entry dialog on demand, same as
        //     the automatic prompt but without waiting for cloud mode to
        //     actually be needed (e.g. to set it up in advance, while still
        //     on WiFi with local UDP working fine).
        final Runnable forceMqttResend = () -> {                       // 5-second-hold gesture handler
            TEXT_ConnectInfo.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); // haptic confirmation
            if (MQTT != null && MQTT.hasCredentials()) {               // a pair is already saved
                _Toast("Resending MQTT credentials...");                // tell the user
                _submitMqttCredentials(MQTT.getUser(), MQTT.getPass(), true);   // interactive - if the saved pair turns out stale, tell them now
            } else {                                                     // nothing saved yet
                if (MQTT != null) MQTT.setPromptDeclined(false);   // explicit re-engagement - this gesture is the deliberate way back in after a decline
                _promptMqttCredentials(null, null, null);                // open the entry dialog on demand
            }
        };
        TEXT_ConnectInfo.setOnTouchListener((v, event) -> {            // custom down/up timer for the 5-second hold
            switch (event.getAction()) {                                 // dispatch on raw touch action
                case android.view.MotionEvent.ACTION_DOWN:                // finger down - arm the timer
                    transportHandler.postDelayed(forceMqttResend, 5000); // schedule the force-resend after 5s
                    break;
                case android.view.MotionEvent.ACTION_UP:                  // finger lifted before 5s
                case android.view.MotionEvent.ACTION_CANCEL:               // gesture cancelled
                    transportHandler.removeCallbacks(forceMqttResend);   // cancel the pending force-resend
                    break;
            }
            return false;                                                // let the touch event keep propagating to the long-click handler
        });

        // Installed-version label, top-left corner above the Diffuser Usage
        // badge - tap it to see "What's new" (bundled CHANGELOG.md, see AGENTS.md)
        TextView versionLabel = findViewById(R.id._version_label);     // bind the version label
        if (versionLabel != null) {                                     // layout actually has the label
            versionLabel.setText("V: " + BuildConfig.VERSION_NAME);     // show the installed version
            versionLabel.setOnClickListener(v -> _ShowChangelog());    // tap to view the changelog
        }

        // Toast
        LAY_TOAST     = findViewById(R.id.ToastLayout);                // bind the toast overlay container
        TEXT_ToastView = findViewById(R.id._toast_view);               // bind the toast message label

        // Console / debug controls
        BTN_ClearConsole = findViewById(R.id._btn_clear_console);      // bind the clear-console button
        BTN_Debug       = findViewById(R.id._btn_debug);               // bind the debug-dialog button

        // Console
        RV_Console       = findViewById(R.id._recyclerconsole);        // bind the console RecyclerView

        consoleAdapter = new ConsoleAdapter();                          // construct the console log adapter
        RV_Console.setLayoutManager(new LinearLayoutManager(this));    // give it a linear layout manager
        RV_Console.setAdapter(consoleAdapter);                          // attach the adapter
        RV_Console.setItemAnimator(null); // high-frequency log lines - skip insert/remove animations

        // Track manual scroll intent directly instead of re-deriving "was near
        // bottom" from layout state on every appended line (see _TermAppend()).
        // The per-line recompute is racy during a fast burst (a K debug dump can
        // land 40+ lines within ~1s, one every ~20ms): each new line's own
        // auto-scroll-to-bottom can fire and settle before the user's drag has
        // moved the list far enough to register as "not at the bottom" yet, so
        // the view gets snapped back under the user's finger, over and over,
        // making scroll-up feel completely blocked during any burst. Setting
        // termUserScrolledAway the instant a drag begins - rather than waiting to
        // see where it ends up - fixes that: the very first touch permanently
        // suspends auto-scroll for this burst, regardless of how the timing lines up.
        RV_Console.addOnScrollListener(new RecyclerView.OnScrollListener() { // tracks manual scroll intent on the console list
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) { // scroll-state transition callback
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {   // user just started a drag
                    termUserScrolledAway = true;               // User took control - Logic
                } else if (newState == RecyclerView.SCROLL_STATE_IDLE) { // the scroll/fling has fully settled
                    // Only re-check "at bottom" once the scroll/fling has FULLY
                    // settled - checking on every onScrolled() delta during an
                    // active drag (the previous version of this listener) was
                    // the actual bug: the very first pixel of a drag-up gesture
                    // hasn't moved the list far enough yet for
                    // findLastVisibleItemPosition() to change, so it still read
                    // "at the bottom" and immediately re-cleared the flag INSIDE
                    // THE SAME GESTURE that had just set it - making the whole
                    // fix a no-op for the ordinary case of scrolling up from the
                    // bottom. Gating on SCROLL_STATE_IDLE instead means this
                    // only re-evaluates once, at rest, after the gesture ends.
                    LinearLayoutManager lm = (LinearLayoutManager) rv.getLayoutManager(); // fetch the layout manager
                    if (lm == null) return;                              // nothing to measure against
                    int lastVisible  = lm.findLastVisibleItemPosition(); // index of the last visible row
                    int itemCountNow = consoleAdapter.getItemCount();   // current total row count
                    boolean atBottom = (lastVisible == RecyclerView.NO_POSITION)
                            || (lastVisible >= itemCountNow - 1);        // true if resting at (or past) the last row
                    termUserScrolledAway = !atBottom;                   // re-arm auto-scroll only if genuinely at the bottom
                }
            }
        });

        BTN_ClearConsole.setOnClickListener(v -> _Console_Clear());    // wire the clear-console button

        BTN_Debug.setOnClickListener(v -> {                             // wire the debug-dialog button
            // DBG → open Debug dialog in console view
            _ShakeButton(BTN_Debug, 500);                                // play the tactile shake feedback
            _SetLayout(LAY_CONSOLE);                                     // switch to the console page
          //  _Console_Clear();
            _Toast("{ DEBUG }");                                        // confirm to the user
            _Debug();                                                    // open the debug grid dialog
        });
    }

    /* ====================================================== */
    /*  Layout switching                                       */
    /* ====================================================== */

    /**
     * Show one of the three tab layouts. The outgoing page slides off one
     * edge while the incoming page slides in from the other, so both are
     * visible at once and the incoming page's layout previews into view
     * as it slides — rather than an abrupt instant swap.
     * Switches instantly with no animation if the target is already the
     * current page (e.g. the very first call on startup).
     *
     * @param layout  LAY_SET, LAY_LEDS, LAY_CONSOLE, or LAY_TELNET
     * @returns void — switches the visible page as a side effect.
     */
    public void _SetLayout(ConstraintLayout layout) {                  // switches the visible top-level page
        int toIndex = _NavIndexOf(layout);                              // resolve the target page's NAV_PAGES index
        if (toIndex < 0) return; // page not in current NAV_PAGES (telnet toggled off)
        int fromIndex = navPageIndex;                                   // remember the current page's index
        navPageIndex  = toIndex;                                        // commit the new current page index
        _updatePageButtonStates(toIndex);                               // repaint the footer nav buttons to match

        ConstraintLayout from = NAV_PAGES[fromIndex];                   // outgoing page layout
        ConstraintLayout to   = NAV_PAGES[toIndex];                     // incoming page layout

        // Stop anything mid-flight first so rapid swipes/taps never leave
        // a page half-animated or in an inconsistent visibility state.
        for (ConstraintLayout page : NAV_PAGES) page.animate().cancel(); // cancel any in-flight page animations

        if (from == to) {                                                // re-selecting the same page (or first-ever call)
            // No real transition (initial layout on startup, or
            // re-selecting the tab we're already on) — just show it.
            for (ConstraintLayout page : NAV_PAGES) page.setVisibility(View.GONE); // hide every page
            to.setTranslationX(0);                                      // reset any leftover offset
            to.setVisibility(View.VISIBLE);                             // show the target page directly
            return;                                                     // no animation needed
        }

        _SlidePageTransition(from, to, toIndex > fromIndex);            // animate the slide between the two pages
    }

    /**
     * Slide the outgoing page off-screen while the incoming page slides
     * in from the opposite edge, in sync, so the new page's content is
     * visible (“previewed”) throughout the transition.
     *
     * @param from           the page currently on screen
     * @param to              the page to bring on screen
     * @param movingForward  true for the TERM ▸ LEDS ▸ SET direction
     *                        (slides left); false for the reverse
     * @returns void — animates the page transition as a side effect.
     */
    private void _SlidePageTransition(ConstraintLayout from, ConstraintLayout to, boolean movingForward) { // animates a slide transition between two pages
        int width = from.getWidth();                                    // measure the outgoing page's width
        if (width <= 0) width = getResources().getDisplayMetrics().widthPixels; // fall back to screen width if not yet laid out

        float outTarget = movingForward ? -width : width;               // outgoing page's off-screen target X
        float inStart    = movingForward ?  width : -width;             // incoming page's off-screen start X

        to.setTranslationX(inStart);                                    // position the incoming page off-screen
        to.setAlpha(1f);                                                 // ensure it's fully opaque
        to.setVisibility(View.VISIBLE);                                 // make it visible (off-screen, about to slide in)

        final int duration = 260;                                       // animation duration, ms
        final DecelerateInterpolator interp = new DecelerateInterpolator(1.5f); // ease-out curve for both legs

        from.animate()
                .translationX(outTarget)
                .setDuration(duration)
                .setInterpolator(interp)
                .withEndAction(() -> {                                   // once the outgoing page has fully left
                    from.setVisibility(View.GONE);                        // hide it
                    from.setTranslationX(0);                              // reset its offset for next time
                })
                .start();                                                // start the outgoing animation

        to.animate()
                .translationX(0)
                .setDuration(duration)
                .setInterpolator(interp)
                .start();                                                // start the incoming animation
    }

    /* ====================================================== */
    /*  Telnet page toggle                                     */
    /* ====================================================== */

    /**
     * Finds a layout's position within NAV_PAGES.
     *
     * @param layout Layout to search for.
     * @returns index of layout in NAV_PAGES, or -1 if not currently a page.
     */
    private int _NavIndexOf(ConstraintLayout layout) {                 // finds a layout's position within NAV_PAGES
        for (int i = 0; i < NAV_PAGES.length; i++) {                    // scan every page slot
            if (NAV_PAGES[i] == layout) return i;                       // found it
        }
        return -1;                                                      // not currently a navigable page
    }

    /**
     * (Re)build NAV_PAGES for the current telnetEnabled state and re-anchor
     * navPageIndex on the page that is on screen. If the telnet page was
     * showing and just got disabled, falls back to the TERM console.
     *
     * @returns void — rebuilds NAV_PAGES and re-anchors navPageIndex as a side effect.
     */
    private void _RebuildNavPages() {                                  // rebuilds NAV_PAGES for the current telnet state
        ConstraintLayout current = (NAV_PAGES != null) ? NAV_PAGES[navPageIndex] : LAY_LEDS; // remember the page currently on screen

        // Telnet is now a floating window, not a swipe page.
        NAV_PAGES = new ConstraintLayout[]{ LAY_CONSOLE, LAY_LEDS, LAY_SET }; // rebuild the fixed 3-page array

        if (current == LAY_TELNET) current = LAY_CONSOLE;              // telnet is no longer a page - fall back to TERM
        navPageIndex = Math.max(0, _NavIndexOf(current));               // re-anchor the index on the (possibly adjusted) current page
    }

    /**
     * TELNET debug toggle (Debug dialog grid, Diffuser cell).
     * ON  – persists the flag, arms the Diffuser pane, reveals the
     *       floating launcher (if not already up for the SmartTV pane).
     * OFF – persists the flag, drops the Diffuser link, and hides the
     *       floating window + launcher only if the SmartTV pane is also
     *       off - otherwise the window stays up showing just that pane.
     *
     * @param on  New state.
     * @returns void — toggles the Diffuser telnet pane as a side effect.
     */
    private void _TelnetSetEnabled(boolean on) {                      // toggles the Diffuser telnet pane on/off
        if (telnetEnabled == on) return;                                // already in the requested state

        telnetEnabled = on;                                             // commit the new state
        getSharedPreferences("FuZz_Telnet", MODE_PRIVATE)
                .edit().putBoolean("ENABLED", on).apply();               // persist the new state

        TELNET.setEnabled(on);                                          // connect/disconnect the Diffuser telnet pane
        _UpdateTelnetPaneVisibility();                                  // sync pane visibility to the new state

        if (on) {                                                        // just turned on
            telnetFab.setVisibility(View.VISIBLE);          // reveal the floating launcher
            _Toast("TELNET { ON }");                                    // confirm to the user
            _Console(false, "►►", "TELNET -> {{#G}ON{##}} tap the {{#C}>_{##}} button"); // log the state change
        } else {                                                         // just turned off
            if (!smarttvTelnetOn) {                                      // hide the window only if the other pane is also off
                _ShowTelnetWindow(false);                   // hide the floating window
                telnetFab.setVisibility(View.GONE);                      // hide the launcher too
            }
            _Toast("TELNET { OFF }");                                   // confirm to the user
            _Console(false, "►►", "TELNET -> {{#R}OFF{##}}");           // log the state change
        }
    }

    /**
     * Shows/hides each telnet pane (SmartTV top, Diffuser bottom) to match
     * which one(s) are actually enabled - a single enabled pane fills the
     * whole window, both together split it evenly (see the panes'
     * layout_weight in activity_main.xml). Call after either
     * _TelnetSetEnabled()/_SmartTvTelnetSetEnabled() changes state, and
     * once at startup after both are restored from prefs.
     *
     * @returns void — syncs pane visibility to the enabled flags as a side effect.
     */
    private void _UpdateTelnetPaneVisibility() {                      // syncs telnet pane visibility to the enabled flags
        View smarttvPane = findViewById(R.id._telnet_smarttv_pane);    // the SmartTV pane container
        View difPane = findViewById(R.id._telnet_dif_pane);            // the Diffuser pane container
        if (smarttvPane != null) smarttvPane.setVisibility(smarttvTelnetOn ? View.VISIBLE : View.GONE); // show/hide the SmartTV pane
        if (difPane != null) difPane.setVisibility(telnetEnabled ? View.VISIBLE : View.GONE); // show/hide the Diffuser pane
    }

    /**
     * MQTT wire-log toggle (Debug dialog grid). ON prints every broker
     * publish ("MQTT S") and receive ("MQTT R") to the console via
     * MqttTransport; OFF returns it to summary-only ("CLOUD ON/LOST/...").
     *
     * @param on  New state.
     * @returns void — toggles MQTT wire-tracing as a side effect.
     */
    private void _MqttLogSetEnabled(boolean on) {                     // toggles MQTT wire-level tracing on/off
        if (mqttLogEnabled == on) return;                               // already in the requested state

        mqttLogEnabled = on;                                            // commit the new state
        getSharedPreferences("FuZz_MqttLog", MODE_PRIVATE)
                .edit().putBoolean("ENABLED", on).apply();               // persist the new state

        _Toast("MQTT LOG { " + (on ? "ON" : "OFF") + " }");            // confirm to the user
        _Console(false, "►►", "MQTT LOG -> {{#" + (on ? "G}ON" : "R}OFF") + "{##}}"); // log the state change
    }

    /**
     * Reports whether MQTT wire-level tracing is currently enabled.
     *
     * @returns true while MQTT R/S wire tracing is enabled (Debug dialog toggle).
     */
    public boolean _MqttLogEnabled() {                                 // reports the MQTT wire-tracing toggle state
        return mqttLogEnabled;                                          // current cached state
    }

    /**
     * SmartTV remote telnet toggle (Debug dialog grid). Sends SET_TELNET_ENABLE
     * to arm the SmartTV's own telnet server, AND connects/disconnects this
     * app's own client for the SmartTV pane (top half of the same floating
     * window the Diffuser pane already used) - previously this only sent
     * the wire command with nowhere in the app to actually view the result.
     * Flashed OFF with no EEPROM persistence on the device side, so the
     * wire command is fire-and-forget; the locally-persisted flag only
     * reflects the last state this app requested, not a confirmed device
     * readback (the pane's own status chip shows the real connection state).
     *
     * @param on  New state.
     * @returns void — toggles the SmartTV telnet server + pane as a side effect.
     */
    private void _SmartTvTelnetSetEnabled(boolean on) {                // toggles the SmartTV's remote telnet server + local pane
        smarttvTelnetOn = on;                                           // commit the new state
        getSharedPreferences("FuZz_SmartTvTelnet", MODE_PRIVATE)
                .edit().putBoolean("ENABLED", on).apply();               // persist the new state

        DATAs.sendTelnetEnable(on);                                     // remotely arm/disarm the SmartTV's telnet server
        TELNET.setSmartTvEnabled(on);                                   // connect/disconnect this app's own client
        _UpdateTelnetPaneVisibility();                                  // sync pane visibility to the new state

        if (on) {                                                        // just turned on
            telnetFab.setVisibility(View.VISIBLE);                      // reveal the floating launcher
        } else if (!telnetEnabled) {                                    // just turned off and the other pane is also off
            _ShowTelnetWindow(false);                                   // hide the floating window
            telnetFab.setVisibility(View.GONE);                         // hide the launcher too
        }

        _Toast("TV TELNET { " + (on ? "ON" : "OFF") + " }");           // confirm to the user
        _Console(false, "►►", "TV TELNET -> {{#" + (on ? "G}ON" : "R}OFF") + "{##}}"); // log the state change
    }

    /**
     * Toggle the floating telnet window (only meaningful while telnet is ON).
     *
     * @returns void — flips the floating window's visibility as a side effect.
     */
    private void _ToggleTelnetWindow() {                               // flips the floating telnet window's visibility
        _ShowTelnetWindow(LAY_TELNET.getVisibility() != View.VISIBLE); // show if hidden, hide if shown
    }

    /**
     * Show or hide the floating telnet window.
     * @param show  true to reveal and bring to front, false to hide.
     * @returns void — shows/hides the floating window as a side effect.
     */
    private void _ShowTelnetWindow(boolean show) {                    // shows or hides the floating telnet window
        if (show) {                                                     // reveal it
            LAY_TELNET.setVisibility(View.VISIBLE);                     // make it visible
            LAY_TELNET.bringToFront();                                  // ensure it draws above other pages
        } else {                                                         // hide it
            LAY_TELNET.setVisibility(View.GONE);                        // hide it entirely
        }
    }

    /**
     * Drag the floating telnet window by its title bar, clamped to the parent.
     *
     * @returns void — wires the drag-to-move touch listener as a side effect.
     */
    @SuppressLint("ClickableViewAccessibility")
    private void _MakeTelnetWindowDraggable() {                       // wires drag-to-move on the telnet window's title bar
        View handle = findViewById(R.id._telnet_drag);                 // the drag-handle view (title bar)
        final float[] d = new float[4];   // downRawX, downRawY, startTX, startTY
        handle.setOnTouchListener((v, e) -> {                          // custom touch handler implementing the drag
            switch (e.getActionMasked()) {                                // dispatch on the raw touch action
                case MotionEvent.ACTION_DOWN:                              // finger down - record the starting state
                    d[0] = e.getRawX(); d[1] = e.getRawY();                 // record the initial raw touch position
                    d[2] = LAY_TELNET.getTranslationX();                    // record the window's current X offset
                    d[3] = LAY_TELNET.getTranslationY();                    // record the window's current Y offset
                    LAY_TELNET.bringToFront();                              // bring the window to the front while dragging
                    return true;                                            // consume the down event
                case MotionEvent.ACTION_MOVE:                              // finger moving - reposition the window
                    View root = (View) LAY_TELNET.getParent();              // the window's parent, for bounds clamping
                    float nx = d[2] + (e.getRawX() - d[0]);                 // proposed new X offset
                    float ny = d[3] + (e.getRawY() - d[1]);                 // proposed new Y offset
                    // keep the window inside the parent bounds
                    float maxX = root.getWidth()  - LAY_TELNET.getWidth()  - LAY_TELNET.getLeft(); // max X offset that keeps it on-screen
                    float maxY = root.getHeight() - LAY_TELNET.getHeight() - LAY_TELNET.getTop();  // max Y offset that keeps it on-screen
                    nx = Math.max(-LAY_TELNET.getLeft(), Math.min(nx, maxX)); // clamp X to the parent bounds
                    ny = Math.max(-LAY_TELNET.getTop(),  Math.min(ny, maxY)); // clamp Y to the parent bounds
                    LAY_TELNET.setTranslationX(nx);                          // apply the clamped X offset
                    LAY_TELNET.setTranslationY(ny);                          // apply the clamped Y offset
                    return true;                                            // consume the move event
            }
            return false;                                                  // let any other action pass through
        });
    }

    /**
     * Make the launcher button movable; a tap (no drag) toggles the window.
     *
     * @returns void — wires the drag/tap touch listener as a side effect.
     */
    @SuppressLint("ClickableViewAccessibility")
    private void _MakeFabMovable() {                                  // wires drag-to-move + tap-to-toggle on the launcher button
        final int slop = ViewConfiguration.get(this).getScaledTouchSlop(); // minimum movement to count as a drag rather than a tap
        final float[] d = new float[4];   // downRawX, downRawY, startTX, startTY
        final boolean[] moved = { false };                              // tracks whether this gesture moved past the slop
        telnetFab.setOnTouchListener((v, e) -> {                       // custom touch handler implementing drag + tap
            switch (e.getActionMasked()) {                                // dispatch on the raw touch action
                case MotionEvent.ACTION_DOWN:                              // finger down - record the starting state
                    d[0] = e.getRawX(); d[1] = e.getRawY();                 // record the initial raw touch position
                    d[2] = telnetFab.getTranslationX();                     // record the button's current X offset
                    d[3] = telnetFab.getTranslationY();                     // record the button's current Y offset
                    moved[0] = false;                                       // reset the moved flag for this gesture
                    return true;                                            // consume the down event
                case MotionEvent.ACTION_MOVE: {                            // finger moving - reposition or mark as a drag
                    float dx = e.getRawX() - d[0], dy = e.getRawY() - d[1]; // delta from the initial touch position
                    if (Math.abs(dx) > slop || Math.abs(dy) > slop) moved[0] = true; // past the slop - this is a drag, not a tap
                    View root = (View) telnetFab.getParent();               // the button's parent, for bounds clamping
                    float nx = d[2] + dx, ny = d[3] + dy;                   // proposed new offsets
                    float maxX = root.getWidth()  - telnetFab.getWidth()  - telnetFab.getLeft(); // max X offset that keeps it on-screen
                    float maxY = root.getHeight() - telnetFab.getHeight() - telnetFab.getTop();  // max Y offset that keeps it on-screen
                    nx = Math.max(-telnetFab.getLeft(), Math.min(nx, maxX)); // clamp X to the parent bounds
                    ny = Math.max(-telnetFab.getTop(),  Math.min(ny, maxY)); // clamp Y to the parent bounds
                    telnetFab.setTranslationX(nx);                          // apply the clamped X offset
                    telnetFab.setTranslationY(ny);                          // apply the clamped Y offset
                    return true;                                            // consume the move event
                }
                case MotionEvent.ACTION_UP:                                // finger lifted - decide tap vs drag
                    if (!moved[0]) { telnetFab.performClick(); _ToggleTelnetWindow(); } // no real movement - treat as a tap
                    return true;                                            // consume the up event
            }
            return false;                                                  // let any other action pass through
        });
    }

    /* ====================================================== */
    /*  Swipe navigation  ([TELNET] ←→ TERM ←→ LEDS ←→ SET)    */
    /* ====================================================== */

    /**
     * Wire the bottom-right TERM/LEDS/SET buttons, and the DUAL COLOR button
     * on the same footer row. Page navigation used to be an ambient
     * horizontal-swipe gesture detected via a dispatchTouchEvent() override -
     * removed entirely (along with its per-widget exemption list and the
     * settings-ScrollView scroll-steal workaround it needed) because it kept
     * fighting real scroll/drag gestures elsewhere in the app (console log,
     * settings list) instead of only catching deliberate page swipes. Three
     * explicit buttons have no such ambiguity. The dual-colour swatch row
     * that used to sit inline here moved into its own popup for the same
     * reason - see LEDManager.showDualColorPopup().
     *
     * Called by: onCreate(), once NAV_PAGES and LED are both ready.
     *
     * @returns void — wires every footer button and starts the dual-color drift as a side effect.
     */
    private void _Init_PageButtons() {                                // wires the footer nav + dual-color buttons
        Button btnTerm = findViewById(R.id._btn_page_term);            // TERM footer button
        Button btnLeds = findViewById(R.id._btn_page_leds);            // LEDS footer button
        Button btnSet  = findViewById(R.id._btn_page_set);             // SET footer button
        PAGE_NAV_BTNS = new Button[]{ btnTerm, btnLeds, btnSet };      // index-parallel to NAV_PAGES

        if (btnTerm != null) btnTerm.setOnClickListener(v -> _NavigateToPage(0)); // TERM - NAV_PAGES[0] (LAY_CONSOLE)
        if (btnLeds != null) btnLeds.setOnClickListener(v -> _NavigateToPage(1)); // LEDS - NAV_PAGES[1]
        if (btnSet  != null) btnSet.setOnClickListener(v -> _NavigateToPage(2));  // SET  - NAV_PAGES[2]

        // Same accent-pill treatment every button/tab in the app already uses for
        // "this one is active" (see SettingsManager._setupCategoryTabs()) - flat
        // outline when idle, tinted+bordered fill + accent text when selected.
        // _SetLayout() ran once already during onCreate (before this method wires
        // the buttons), so sync the visuals to whatever page that landed on now.
        for (Button b : PAGE_NAV_BTNS) {                                // walk every footer nav button
            if (b != null) b.setTypeface(null, Typeface.BOLD);         // make the label bold
        }
        _updatePageButtonStates(navPageIndex);                          // paint the correct selected/idle styling now

        BTN_DualColorOpen = findViewById(R.id._btn_dualcolor_open);    // bind the DUAL COLOR footer button
        if (BTN_DualColorOpen != null) {                                 // layout actually has the button
            BTN_DualColorOpen.setTypeface(null, Typeface.BOLD);         // make the label bold
            BTN_DualColorOpen.setOnClickListener(v -> LED.showDualColorPopup()); // wire it to open the dual-color popup
        }
        _startDualColorButtonCycle();                                   // start the endless color-drift animation
    }

    /** Duration (ms) of one leg of the DUAL COLOR button's colour drift - slow and gentle on purpose. */
    private static final int DUAL_COLOR_CYCLE_MS = 6000;               // duration of one drift leg, ms

    /**
     * Starts (once) an endless, slow left/right colour drift on the DUAL
     * COLOR button - a fresh high-contrast random pair every
     * DUAL_COLOR_CYCLE_MS, smoothly cross-faded in rather than cut, so the
     * button's own fill literally reads as "two colours, one left one
     * right" - matching exactly what it opens. Text stays a fixed dark
     * colour (wheel_label_text, the same one already used for labels sat
     * on top of colourful wheel backgrounds elsewhere in the app) since
     * _randomDualColorPair() always keeps brightness high, so it stays
     * legible against every hue without needing to track the fill.
     * Called once from _Init_PageButtons(); runs for the Activity's
     * lifetime and is cancelled in onDestroy().
     *
     * @returns void — starts the endless drift animation as a side effect.
     */
    private void _startDualColorButtonCycle() {                       // starts the endless dual-color button drift
        if (BTN_DualColorOpen == null || dualColorCycleAnim != null) return; // no button, or already running

        float dp = getResources().getDisplayMetrics().density;         // dp-to-px scale factor
        int[] start = _randomDualColorPair();                          // roll the starting color pair

        dualColorBtnBg = new DualColorPillDrawable(start[0], start[1]); // build the live-tintable pill background
        dualColorBtnBg.setStroke(1.5f * dp, ThemeManager.getColor(this, R.color.skbar_settings_title)); // themed border
        BTN_DualColorOpen.setBackground(dualColorBtnBg);                // apply the background
        BTN_DualColorOpen.setTextColor(ThemeManager.getColor(this, R.color.wheel_label_text)); // fixed legible text color

        _dualColorCycleStep(start[0], start[1]);                        // start the first drift leg
    }

    /**
     * One leg of the endless drift: smoothly morphs the button's fill from
     * (fromC1, fromC2) to a freshly-rolled random pair over
     * DUAL_COLOR_CYCLE_MS, then immediately rolls and starts the next leg
     * on completion - see _startDualColorButtonCycle().
     *
     * @param fromC1 Left color to start this leg from.
     * @param fromC2 Right color to start this leg from.
     * @returns void — animates one drift leg and schedules the next as a side effect.
     */
    private void _dualColorCycleStep(int fromC1, int fromC2) {         // animates one leg of the endless color drift
        int[] target = _randomDualColorPair();                          // roll this leg's target color pair
        ArgbEvaluator eval = new ArgbEvaluator();                       // ARGB interpolator

        dualColorCycleAnim = ValueAnimator.ofFloat(0f, 1f);             // drives the 0..1 morph progress
        dualColorCycleAnim.setDuration(DUAL_COLOR_CYCLE_MS);            // one leg's duration
        dualColorCycleAnim.setInterpolator(new AccelerateDecelerateInterpolator()); // smooth ease-in/ease-out
        dualColorCycleAnim.addUpdateListener(a -> {                     // per-frame update callback
            float f = (float) a.getAnimatedValue();                     // current morph progress, 0..1
            int c1 = (int) eval.evaluate(f, fromC1, target[0]);         // interpolated left color
            int c2 = (int) eval.evaluate(f, fromC2, target[1]);         // interpolated right color
            if (dualColorBtnBg != null) dualColorBtnBg.setColors(c1, c2); // apply the interpolated colors to the background
        });
        // cancel() also fires onAnimationEnd (after onAnimationCancel), so
        // without this flag onDestroy()'s cancel() would immediately chain
        // into a brand-new animator right as the Activity goes away.
        dualColorCycleAnim.addListener(new AnimatorListenerAdapter() { // lifecycle listener to chain the next leg
            private boolean cancelled = false;                          // true once onAnimationCancel has fired

            @Override
            public void onAnimationCancel(Animator animation) {         // called when cancel() is invoked (e.g. onDestroy())
                cancelled = true;                                        // mark as cancelled so onAnimationEnd doesn't chain
            }

            @Override
            public void onAnimationEnd(Animator animation) {            // called when this leg finishes (naturally or via cancel)
                if (!cancelled) _dualColorCycleStep(target[0], target[1]); // chain the next leg unless this was a real cancel
            }
        });
        dualColorCycleAnim.start();                                     // start this leg
    }

    /**
     * High-saturation, high-brightness random HSV pair (a random hue plus a
     * 120-180 degree complementary offset) - same recipe as
     * LEDManager.reloadRandDualColor(), duplicated locally rather than
     * shared since this can start before LED is constructed in onCreate.
     * Brightness is kept high on purpose so BTN_DualColorOpen's fixed dark
     * text stays readable against every hue this ever rolls.
     *
     * @returns int[]{c1, c2} — a random high-contrast complementary color pair.
     */
    private int[] _randomDualColorPair() {                             // rolls a random high-contrast complementary color pair
        Random rnd    = new Random();                                    // random source
        float  hue1   = rnd.nextFloat() * 360f;                         // random base hue, 0-360
        float  offset = 120f + (rnd.nextFloat() * 60f);                 // complementary offset, 120-180 degrees
        float  hue2   = (hue1 + offset) % 360f;                         // second hue, wrapped into 0-360
        int c1 = Color.HSVToColor(new float[]{hue1, 0.85f, 0.9f});      // first color, high saturation + brightness
        int c2 = Color.HSVToColor(new float[]{hue2, 0.85f, 0.9f});      // second color, high saturation + brightness
        return new int[]{c1, c2};                                       // return the pair
    }

    /** Drives the selected nav button's marching-dash stroke - see _startNavStrokeRun(). */
    private ValueAnimator navStrokeRunAnim;                             // shared marching-dash animator for the selected nav button

    /** Duration (ms) for the dashes to march exactly one full dash+gap cycle - the loop point, so it never visibly "pops". */
    private static final int NAV_STROKE_RUN_MS = 600;                  // duration of one full dash+gap march cycle

    /**
     * Re-paints the TERM/LEDS/SET footer buttons so the one matching
     * activeIndex reads as "you are here": tinted fill + a marching-dash
     * accent stroke that endlessly runs around its perimeter (see
     * RunningStrokeDrawable), versus a plain static outline + muted text
     * for the other two. Called on every page change (_SetLayout()) and
     * on theme switch (applyThemeColors()) so it never goes stale.
     *
     * @param activeIndex  index into NAV_PAGES / PAGE_NAV_BTNS of the page now on screen.
     * @returns void — repaints the footer nav buttons as a side effect.
     */
    private void _updatePageButtonStates(int activeIndex) {           // repaints the footer nav buttons for the active page
        if (PAGE_NAV_BTNS == null) return;                              // buttons not wired yet

        float dp = getResources().getDisplayMetrics().density;         // dp-to-px scale factor
        int colorActive   = ThemeManager.getColor(this, R.color.skbar_settings_title); // active button text/stroke color
        int colorInactive = ThemeManager.getColor(this, R.color.text_muted_grey);      // inactive button text color
        int fillActive    = ThemeManager.getColor(this, R.color.tab_active_tint);      // active button fill color
        int strokeIdle    = ThemeManager.getColor(this, R.color.stroke_line_color);    // inactive button outline color

        for (int i = 0; i < PAGE_NAV_BTNS.length; i++) {                // walk every footer nav button
            Button b = PAGE_NAV_BTNS[i];                                  // this button
            if (b == null) continue;                                     // layout may not have every slot
            boolean sel = (i == activeIndex);                            // is this the active page's button

            if (sel) {                                                   // active - marching-dash accent background
                RunningStrokeDrawable bg = new RunningStrokeDrawable(
                        fillActive, colorActive, 1.5f * dp, 6f * dp, 4f * dp); // build the marching-dash drawable
                b.setBackground(bg);                                      // apply it
            } else {                                                     // inactive - plain static outline
                GradientDrawable bg = new GradientDrawable();             // plain rounded-rect background
                // Fully-rounded pill (radius = half the button's fixed 32dp
                // height, matching activity_main.xml's _btn_page_* layout_height),
                // same shape as the active button's RunningStrokeDrawable pill -
                // was 8dp before, a noticeably squarer rounded-rect than the
                // active state's true pill.
                bg.setCornerRadius(16 * dp);                                // fully-rounded pill corners, matching the active button's shape
                bg.setColor(Color.TRANSPARENT);                           // no fill
                bg.setStroke(Math.round(1f * dp), strokeIdle);            // thin idle-colored outline
                b.setBackground(bg);                                      // apply it
            }
            b.setTextColor(sel ? colorActive : colorInactive);           // tint the label to match selected state
        }

        _startNavStrokeRun();                                           // ensure the shared marching-dash animator is running
    }

    /**
     * Starts (once) a shared, endless ValueAnimator that advances
     * dashPhase through exactly one RunningStrokeDrawable dash+gap cycle
     * per loop, INFINITE repeat - same "one shared animator, not one per
     * button" convention as LEDManager's LED_SelectPulseAnim, so the
     * marching motion is driven from a single clock no matter which
     * button is currently selected. Re-entrant: _updatePageButtonStates()
     * calls this on every page change, but the animator itself is only
     * ever created once (it already applies to whichever button is
     * selected NOW, since it reads PAGE_NAV_BTNS[navPageIndex] fresh on
     * every frame rather than holding a stale reference).
     *
     * @returns void — starts the shared marching-dash animator as a side effect.
     */
    private void _startNavStrokeRun() {                                // starts the shared marching-dash animator, once
        if (navStrokeRunAnim != null) return;                           // already running

        navStrokeRunAnim = ValueAnimator.ofFloat(0f, 1f);               // drives the 0..1 dash-phase progress
        navStrokeRunAnim.setDuration(NAV_STROKE_RUN_MS);                // one full march cycle's duration
        navStrokeRunAnim.setRepeatCount(ValueAnimator.INFINITE);        // loop forever
        navStrokeRunAnim.setInterpolator(null); // linear - constant marching speed
        navStrokeRunAnim.addUpdateListener(a -> {                       // per-frame update callback
            if (PAGE_NAV_BTNS == null || navPageIndex < 0 || navPageIndex >= PAGE_NAV_BTNS.length) return; // nothing selected yet
            Button selBtn = PAGE_NAV_BTNS[navPageIndex];                 // the currently-selected button
            if (selBtn == null) return;                                  // slot not populated
            android.graphics.drawable.Drawable bg = selBtn.getBackground(); // its current background
            if (!(bg instanceof RunningStrokeDrawable)) return;         // not currently showing the marching-dash style
            RunningStrokeDrawable rsd = (RunningStrokeDrawable) bg;     // cast to the marching-dash drawable
            float f = (float) a.getAnimatedValue();                     // current progress, 0..1
            rsd.setDashPhase(f * rsd.getCycleLengthPx());               // advance the dash phase proportionally
        });
        navStrokeRunAnim.start();                                       // start the animator
    }

    /**
     * Move to the page at the given index in NAV_PAGES (refresh request
     * included). No-ops silently if index is out of range (shouldn't happen -
     * the three page buttons only ever pass 0/1/2).
     *
     * @param index  Position in NAV_PAGES (TERM / LEDS / SET)
     * @returns void — switches page and re-requests that page's live data as a side effect.
     */
    private void _NavigateToPage(int index) {                         // switches page and re-requests that page's live data
        if (index < 0 || index >= NAV_PAGES.length) return;             // out of range, shouldn't happen

        ConstraintLayout target = NAV_PAGES[index];                     // the page being navigated to

        if (target == LAY_SET) {                                        // navigating to SET
            _SetLayout(LAY_SET);                                         // switch the visible page
            DATAs.sendSetting(-1, SET.SET_Info, SET.SET_TOTAL);         // re-request all settings
        } else if (target == LAY_LEDS) {                                // navigating to LEDS
            _SetLayout(LAY_LEDS);                                        // switch the visible page
            DATAs.sendGetColor();                                        // re-request LED colors
        } else {                                                         // navigating to TERM
            _SetLayout(LAY_CONSOLE);                                     // switch the visible page
        }
    }

    /* ====================================================== */
    /*  Background GIF management                             */
    /* ====================================================== */

    /**
     * Load the previously selected background GIF from SharedPreferences
     * and, if valid, move the SET background SeekBar to its index.
     * Called from onCreate.
     *
     * @returns void — loads and applies the saved background GIF as a side effect.
     */
    public void _InitBackgroundImages() {                              // loads and applies the previously-saved background GIF
        _LoadBackgroundImages();                                        // rebuild the GIF list from the saved folder

        if (bgImageList == null || bgImageList.isEmpty()) return;      // nothing to restore

        String savedName = getSharedPreferences("FuZz_Background", MODE_PRIVATE)
                .getString("BG_FILE", null);                             // read the previously-selected filename

        if (savedName == null || savedName.isEmpty()) {                // nothing was ever selected
            Log.e("BG_ACTIVITY", "Background image file is not set in shared preferences."); // log for diagnostics
            return;                                                      // nothing to apply
        }

        // Find the saved file and apply it
        DocumentFile found = null;                                      // matching file, if found
        for (DocumentFile f : bgImageList) {                             // scan the loaded GIF list
            if (f.getName().equals(savedName)) { found = f; break; }    // match by filename
        }

        if (found == null || !found.exists()) {                        // saved file is missing/deleted
            getSharedPreferences("FuZz_Background", MODE_PRIVATE)
                    .edit().remove("BG_FILE").apply();                   // clear the stale preference
            Log.e("BG_ACTIVITY", "Background image file not found: " + savedName); // log for diagnostics
        } else {                                                         // found it - apply it
            _SetBackgroundImage(found);                                  // display the saved GIF
            Log.d("BG_ACTIVITY", "Background image loaded: " + found.getName()); // log for diagnostics
        }
    }

    /**
     * Enumerate .gif files from the persisted directory and rebuild the
     * list consumed by BackgroundPopup.
     * Each thumbnail is a 72×72 dp GifImageView; tapping one calls
     * _SetBackgroundImage() and highlights the selection.
     *
     * @returns void — rebuilds bgImageList from the persisted folder as a side effect.
     */
    public void _LoadBackgroundImages() {                              // rebuilds bgImageList from the persisted background folder
        bgImagesLoaded = false;                                         // mark as not-yet-loaded until this succeeds

        String bgDir = getSharedPreferences("FuZz_Background", MODE_PRIVATE)
                .getString("BG_DIR", null);                              // read the persisted folder URI

        if (bgDir == null || bgDir.isEmpty()) {                        // no folder chosen yet
            Log.e("BG_ACTIVITY", "Background image directory is empty/not set."); // log for diagnostics
            return;                                                      // nothing to load
        }

        DocumentFile dir = DocumentFile.fromTreeUri(this, Uri.parse(bgDir)); // resolve the folder URI to a DocumentFile
        if (dir == null || !dir.isDirectory()) {                       // folder is missing/invalid
            Log.e("BG_ACTIVITY", "BG directory does not exist or is not a directory."); // log for diagnostics
            return;                                                      // nothing to load
        }

        bgImageList = new ArrayList<>();                                // fresh list for this scan
        for (DocumentFile f : dir.listFiles()) {                        // walk every entry in the folder
            if (f.isFile() && f.getName() != null && f.getName().endsWith(".gif")) { // only real .gif files
                bgImageList.add(f);                                      // add it to the list
                Log.d("BG_ACTIVITY", "BG image found: " + f.getName()); // log for diagnostics
            }
        }

        if (bgImageList.isEmpty()) {                                    // folder had no GIFs
            _Toast("NO GIF IMAGES FOUND");                              // tell the user
            Log.e("BG_ACTIVITY", "No background images found.");       // log for diagnostics
            return;                                                      // nothing more to do
        }

        // Rebuild filmstrip thumbnails
        bgImagesLoaded = true;                                          // mark as successfully loaded
    }

    /**
     * Display a GIF as the app background.
     * Saves the file name to SharedPreferences so it survives restarts.
     *
     * @param bgImage  DocumentFile pointing to the .gif to display.
     *                 Must not be null and must exist.
     * @returns void — displays and persists the chosen background as a side effect.
     */
    public void _SetBackgroundImage(DocumentFile bgImage) {            // displays and persists a chosen background GIF
        GifImageView gifView = findViewById(R.id.gifBackground);       // the background GIF view

        if (bgImage == null || !bgImage.exists()) {                    // file missing/invalid
            Log.e("BG_ACTIVITY", "BG image file does not exist: " + bgImage); // log for diagnostics
            _Toast("GIF NOT FOUND" + (bgImage != null ? " > " + bgImage.getName() : "")); // tell the user
            return;                                                      // nothing to display
        }

        try {
            GifDrawable gif = new GifDrawable(
                    getContentResolver(), bgImage.getUri());             // decode the GIF from its URI
            gifView.setImageDrawable(gif);                              // display it

            // Update label (strip .gif extension)
            String name = bgImage.getName();                            // filename for logging/labeling
            if (name != null && name.endsWith(".gif")) {                // strip the extension for display
                name = name.substring(0, name.length() - 4);            // drop the trailing ".gif"
            }
            // The BG button keeps its own label; the popup shows which GIF
            // is active by outlining its row, so nothing to write here.

            // Persist selected file name
            getSharedPreferences("FuZz_Background", MODE_PRIVATE)
                    .edit().putString("BG_FILE", bgImage.getName()).apply(); // save the filename for next launch
            bgImageSet = bgImage.getName();                              // remember the currently-displayed filename

            Log.d("BG_ACTIVITY", "Background image set: " + bgImage.getName()); // log for diagnostics
        } catch (IOException e) {                                       // GIF decode failed
            Log.e("BG_ACTIVITY", "Error loading GIF drawable", e);      // log the failure
            _Toast("GIF NOT SET > " + bgImage.getName());               // tell the user
        }
    }

    /* ====================================================== */
    /*  Debug dialog                                          */
    /* ====================================================== */

    /**
     * Show the debug dialog: a pinned HEALTH row (DIAG::CAT_HEALTH, always
     * visible) above a tabbed grid (NETWORK / VISUAL / SENSOR / SYSTEM /
     * TOOLS - see DEBUG_TAB_NAME). Tapping a category cell fires that
     * DIAG_HEALTH request without closing the dialog, so several
     * categories can be checked in one open, same as the flat grid this
     * replaces.
     *
     * Items come from SET.SET_Debug[], grouped into tabs by
     * SET.SET_DebugFlagGroup[] (see that field's doc comment).
     * BTN_Debug (DBG, Term tab) triggers this from _Init_Global().
     *
     * @returns void — shows the debug dialog as a side effect.
     */
    private void _Debug() {                                           // shows the debug dialog (pinned HEALTH + tabbed grid)
        AlertDialog.Builder builder = new AlertDialog.Builder(this);   // dialog builder
        LayoutInflater inflater = getLayoutInflater();                 // layout inflater for the dialog body
        View view = inflater.inflate(R.layout.lay_debug_list, null);   // inflate the debug-list layout
        builder.setView(view);                                          // attach it to the dialog

        // Fresh inflate every open - never touched by anyone's applyThemeColors(),
        // so paint it here or it always shows the AMBER-original look.
        ThemeManager.tintFrameStroke(this, view, R.color.stroke_line_color); // theme the dialog's frame stroke
        ThemeManager.paintPanelFill(this, view, R.color.panel_gradient_end, 80); // mostly-opaque panel - _stroke_line's own gradient is too see-through for this dialog
        TextView header = view.findViewById(R.id.dbg_header_label);    // the dialog's header label
        if (header != null) header.setTextColor(ThemeManager.getColor(this, R.color.text_muted_grey)); // theme it

        AlertDialog alert = builder.create();                           // build the dialog, referenced by the listeners below

        // -- pinned HEALTH row - always category 0, no tab owns it -----------
        int healthAccent = ThemeManager.getColor(this, R.color.skbar_settings_title); // shared accent, same one DEBUG_TAB_TOOLS uses
        View healthRow = view.findViewById(R.id.dbg_health_pin);       // the pinned HEALTH row
        android.graphics.drawable.GradientDrawable healthBg = new android.graphics.drawable.GradientDrawable(); // pinned row background
        healthBg.setColor(android.graphics.Color.argb(36,
                android.graphics.Color.red(healthAccent), android.graphics.Color.green(healthAccent), android.graphics.Color.blue(healthAccent))); // faint accent fill
        healthBg.setStroke((int) (1 * getResources().getDisplayMetrics().density), healthAccent); // accent outline
        healthBg.setCornerRadius(8 * getResources().getDisplayMetrics().density); // rounded corners
        healthRow.setBackground(healthBg);                              // apply the background
        ((TextView) view.findViewById(R.id.dbg_health_name)).setTextColor(ThemeManager.getColor(this, R.color.contrast_text_light)); // near-white name
        ((TextView) view.findViewById(R.id.dbg_health_sub)).setTextColor(ThemeManager.getColor(this, R.color.text_secondary)); // themed subtitle
        ((TextView) view.findViewById(R.id.dbg_health_chevron)).setTextColor(healthAccent); // accent chevron
        healthRow.setOnClickListener(v -> _fireDebug(0));               // category 0 = HEALTH, always index 0 - dialog stays open

        // -- pinned REALTIME row - opens the live-monitor dashboard popup -----
        int realtimeAccent = ThemeManager.getColor(this, R.color.terminal_accent_cyan); // distinct accent from HEALTH's, matches the popup's own live-data cyan
        View realtimeRow = view.findViewById(R.id.dbg_realtime_pin);   // the pinned REALTIME row
        android.graphics.drawable.GradientDrawable realtimeBg = new android.graphics.drawable.GradientDrawable(); // pinned row background
        realtimeBg.setColor(android.graphics.Color.argb(36,
                android.graphics.Color.red(realtimeAccent), android.graphics.Color.green(realtimeAccent), android.graphics.Color.blue(realtimeAccent))); // faint accent fill
        realtimeBg.setStroke((int) (1 * getResources().getDisplayMetrics().density), realtimeAccent); // accent outline
        realtimeBg.setCornerRadius(8 * getResources().getDisplayMetrics().density); // rounded corners
        realtimeRow.setBackground(realtimeBg);                          // apply the background
        ((TextView) view.findViewById(R.id.dbg_realtime_name)).setTextColor(ThemeManager.getColor(this, R.color.contrast_text_light)); // near-white name
        ((TextView) view.findViewById(R.id.dbg_realtime_sub)).setTextColor(ThemeManager.getColor(this, R.color.text_secondary)); // themed subtitle
        ((TextView) view.findViewById(R.id.dbg_realtime_chevron)).setTextColor(realtimeAccent); // accent chevron
        realtimeRow.setOnClickListener(v -> _openRealtimeMonitor());   // opens the live-monitor popup, dialog stays open behind it

        // -- tabbed grid ------------------------------------------------------
        GridView gv = view.findViewById(R.id.grid_debug_item);         // the 2-column debug grid
        DebugGridAdapter adapter = new DebugGridAdapter();              // tab-filtered grid adapter
        gv.setAdapter(adapter);                                         // bind it

        LinearLayout tabStrip = view.findViewById(R.id.dbg_tab_strip);  // the tab-pill container
        tabStrip.removeAllViews();                                      // defensive - clear any leftover pills
        TextView[] tabViews = new TextView[DEBUG_TAB_NAME.length];      // one pill per tab, kept for restyling on selection change
        debugActiveTab = 0;                                              // always reopen on the first tab (NETWORK)
        for (int t = 0; t < DEBUG_TAB_NAME.length; t++) {                // build each tab pill
            final int tabIndex = t;                                      // captured for the click listener below
            TextView tab = new TextView(this);                           // this tab's pill
            tab.setText(DEBUG_TAB_NAME[t]);                               // tab label
            tab.setTextSize(10);                                        // small pill text
            tab.setTypeface(tab.getTypeface(), android.graphics.Typeface.BOLD); // bold label
            int padH = (int) (12 * getResources().getDisplayMetrics().density); // horizontal pill padding
            int padV = (int) (6  * getResources().getDisplayMetrics().density); // vertical pill padding
            tab.setPadding(padH, padV, padH, padV);                     // apply padding
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT); // wrap-content sizing
            if (t > 0) lp.leftMargin = (int) (6 * getResources().getDisplayMetrics().density); // gap between pills
            tab.setLayoutParams(lp);                                     // apply layout params
            tab.setOnClickListener(v -> {                                // tap handler for this tab
                debugActiveTab = tabIndex;                                // commit the new active tab
                _renderDebugTabs(tabViews);                              // restyle every pill for the new selection
                adapter.rebuild();                                       // recompute + refresh the grid for this tab
            });
            tabStrip.addView(tab);                                       // add the pill to the strip
            tabViews[t] = tab;                                           // remember it for restyling
        }
        _renderDebugTabs(tabViews);                                     // paint the initial selection (tab 0)
        adapter.rebuild();                                               // populate the grid for tab 0

        gv.setOnItemClickListener((parent, v, position, id) -> {       // tap handler for every visible grid cell
            int cellIndex = adapter.cellAt(position);                   // underlying cell index - real SET_Debug index, or a virtual tool index
            if (cellIndex == SET.SET_Debug.length) {          // virtual TELNET cell
                _TelnetSetEnabled(!telnetEnabled);                       // flip the Diffuser telnet toggle
                adapter.notifyDataSetChanged();                          // refresh the grid to show the new state
                return;                                                  // handled
            }
            if (cellIndex == SET.SET_Debug.length + 1) {       // virtual MQTT LOG cell
                _MqttLogSetEnabled(!mqttLogEnabled);                     // flip the MQTT wire-log toggle
                adapter.notifyDataSetChanged();                          // refresh the grid to show the new state
                return;                                                  // handled
            }
            if (cellIndex == SET.SET_Debug.length + 2) {       // virtual TV TELNET cell
                _SmartTvTelnetSetEnabled(!smarttvTelnetOn);              // flip the SmartTV telnet toggle
                adapter.notifyDataSetChanged();                          // refresh the grid to show the new state
                return;                                                  // handled
            }
            if (cellIndex == SET.SET_Debug.length + 3) {       // virtual MQTT CRED cell
                alert.dismiss();                                         // close the debug dialog first
                _promptMqttCredentials(MQTT != null ? MQTT.getUser() : null,
                        MQTT != null ? MQTT.getPass() : null, null);    // open the credentials dialog, pre-filled if saved
                return;                                                  // handled
            }
            if (cellIndex == SET.SET_Debug.length + 4) {       // virtual LOG FLAGS cell
                alert.dismiss();                                         // close the debug dialog first
                _showDebugFlagsPopup();                                  // open the runtime debug-flags popup
                return;                                                  // handled
            }
            _fireDebug(cellIndex);                                      // send the real diagnostic-dump request, dialog stays open
        });

        alert.setCanceledOnTouchOutside(true);                          // allow dismissing by tapping outside
        alert.show();                                                   // display the dialog

        int w = (int) (getResources().getDisplayMetrics().widthPixels  * 0.86); // 86% of screen width - a touch wider than the old flat grid's 82%, room for 5 tab pills
        alert.getWindow().setLayout(w, android.view.WindowManager.LayoutParams.WRAP_CONTENT); // size the dialog window
        alert.getWindow().setBackgroundDrawableResource(
                android.R.color.transparent);                           // transparent window chrome (the view supplies its own bg)
    }

    /** Re-arm/poll intervals for the DBG > REALTIME popup's tab row, ms - index-parallel to its 8 tabs (rtm_iv_off/300/500/.../4000); 0 = OFF (disarm). Same choices LEDsTools' segmented control offers, all comfortably under the board's ~5s lease. */
    private static final int[] REALTIME_INTERVAL_TAB_MS = { 0, 300, 500, 1000, 1500, 2000, 3000, 4000 };
    /** Index into REALTIME_INTERVAL_TAB_MS the tab row opens on. */
    private static final int REALTIME_INTERVAL_DEFAULT_TAB = 5; // 2000ms

    /**
     * Paints one DBG > REALTIME pin pill - the whole pill fills solid
     * green when on, solid red when off, with its name text in dark ink
     * (readable against both fill colors, no separate light/dark variant
     * needed). Deliberately reads the raw @color/realtime_pill_on_green
     * and @color/realtime_pill_off_red resources via ContextCompat rather
     * than ThemeManager.getColor() - the latter hue-rotates its input to
     * match whichever theme is active, which is exactly what a debug
     * on/off readout must NOT do (a themed pill can drift toward the
     * active hue and stop reading as unambiguously green/red). Builds a
     * fresh GradientDrawable per call rather than sharing one instance
     * across the 3 pills - GradientDrawable state is mutable and
     * setBackground() doesn't clone it, so 3 Views sharing one instance
     * would all repaint together the moment any one of them changed
     * state. A plain instance method rather than a stored lambda/
     * BiConsumer - java.util.function needs API 24+ or core library
     * desugaring, neither of which this app has (minSdk 21).
     *
     * @param pill The pill's own container View to fill solid.
     * @param name The pill's name TextView, inked dark for contrast.
     * @param on   True for a solid-green pill, false for solid-red.
     * @returns void — repaints the pill fill and name as a side effect.
     */
    private void _setPillState(View pill, TextView name, boolean on) { // paints one REALTIME pin pill solid green/red, on or off
        android.graphics.drawable.GradientDrawable fill = new android.graphics.drawable.GradientDrawable(); // this pill's fill
        fill.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        fill.setCornerRadius(999f);                                     // clamped to a full pill regardless of the view's actual height
        int onColor  = ContextCompat.getColor(this, R.color.realtime_pill_on_green); // fixed, unthemed - see doc comment
        int offColor = ContextCompat.getColor(this, R.color.realtime_pill_off_red);  // fixed, unthemed
        fill.setColor(on ? onColor : offColor);                         // solid green when on, solid red when off
        pill.setBackground(fill);                                       // apply it
        name.setTextColor(ContextCompat.getColor(this, R.color.contrast_text_dark)); // dark ink reads on both fill colors
    }

    /**
     * Lights the first {@code litCount} blocks of a DBG > REALTIME
     * dashboard-style segment bar (the LUX bracket bar or the RSSI WiFi
     * icon) in the app's accent copper, leaving the rest a dim neutral
     * tone - the same "discrete level, not a continuous fill" reading as
     * a phone's own signal-strength icon.
     *
     * @param segs     The bar's blocks, in lit-first order.
     * @param litCount How many of them should read as lit; out-of-range values are clamped.
     * @returns void — repaints the blocks as a side effect.
     */
    private void _setSegBar(View[] segs, int litCount) {
        int lit   = ContextCompat.getColor(this, R.color.colorAccent);
        int unlit = 0xFF3A3226;                                         // fixed dim neutral, matches the bar's own track color elsewhere
        int clamped = Math.max(0, Math.min(segs.length, litCount));
        for (int i = 0; i < segs.length; i++) segs[i].setBackgroundColor(i < clamped ? lit : unlit);
    }

    /**
     * Maps a WiFi RSSI dBm reading to a 0..5 lit-bar count for the
     * REALTIME popup's signal icon - the same "unusable..excellent"
     * thresholds Android's own status bar uses for its 4-bar icon,
     * extended one step further for a 5th bar.
     *
     * @param rssiDbm Signal strength, dBm (negative; less negative = stronger).
     * @returns 0 (no signal) through 5 (excellent).
     */
    private int _rssiBarCount(int rssiDbm) {
        if (rssiDbm >= -50) return 5;
        if (rssiDbm >= -60) return 4;
        if (rssiDbm >= -67) return 3;
        if (rssiDbm >= -75) return 2;
        if (rssiDbm >= -85) return 1;
        return 0;
    }

    /**
     * Shows the DBG > REALTIME popup - a live 4-channel dashboard (TV
     * sense pin, motion pins, light sensor, WiFi RSSI + free RAM)
     * streamed from the board while this popup is open, at whichever
     * cadence the interval dropdown is set to (changing it takes effect
     * on the next tick - no separate start/stop step). The TV/COM/BED
     * pins render as lit/dim LED dots, matching this app's own LED-panel
     * language; the remaining fields render as one compact text readout.
     * Arms the stream on open (SET_LIVE_MONITOR on=1), keeps re-arming it
     * so the board's own ~5s lease never expires while genuinely
     * watching, and disarms it (on=0) the moment this popup closes for
     * any reason - see DataSend.sendLiveMonitor(), LiveMonitorBridge, and
     * TELEM_LIVE_MONITOR's protocol note for the full picture. The
     * underlying DBG dialog stays open behind this one, same as the
     * pinned HEALTH row's own behaviour.
     *
     * @returns void — shows the popup as a side effect.
     */
    private void _openRealtimeMonitor() {                              // shows the live-monitor dashboard popup
        AlertDialog.Builder builder = new AlertDialog.Builder(this);   // dialog builder
        LayoutInflater inflater = getLayoutInflater();                 // layout inflater for the popup body
        View view = inflater.inflate(R.layout.lay_realtime_monitor, null); // inflate the popup layout
        builder.setView(view);                                          // attach it to the dialog
        ThemeManager.tintFrameStroke(this, view, R.color.stroke_line_color); // theme the popup's frame stroke, same as every other custom dialog here
        ThemeManager.paintPanelFill(this, view, R.color.panel_gradient_end, 100); // fully opaque - this popup is read constantly while streaming, no wallpaper bleed-through

        AlertDialog dialog = builder.create();                          // build the dialog, referenced by the listeners below

        int greenOn  = ThemeManager.getColor(this, R.color.status_on_green); // "active/on" tint

        android.graphics.drawable.GradientDrawable dotBg = new android.graphics.drawable.GradientDrawable(); // live-dot background
        dotBg.setShape(android.graphics.drawable.GradientDrawable.OVAL); // round dot
        dotBg.setColor(greenOn);                                        // steady green while this popup is open and armed
        view.findViewById(R.id.rtm_live_dot).setBackground(dotBg);     // apply it

        View pillTv  = view.findViewById(R.id.rtm_pill_tv);            // TV sense pin - whole pill container
        View pillCom = view.findViewById(R.id.rtm_pill_com);           // COM motion pin - whole pill container
        View pillBed = view.findViewById(R.id.rtm_pill_bed);           // BED motion pin - whole pill container
        TextView nameTv  = view.findViewById(R.id.rtm_name_tv);        // TV sense pin - pill name
        TextView nameCom = view.findViewById(R.id.rtm_name_com);       // COM motion pin - pill name
        TextView nameBed = view.findViewById(R.id.rtm_name_bed);       // BED motion pin - pill name
        TextView chipPin  = view.findViewById(R.id.rtm_chip_pin_val);   // pin raw - label chip value
        TextView chipLux  = view.findViewById(R.id.rtm_chip_lux_val);  // lux raw/bracket - label chip value
        TextView chipRssi = view.findViewById(R.id.rtm_chip_rssi_val); // rssi dBm - label chip value
        TextView chipRam  = view.findViewById(R.id.rtm_chip_ram_val);  // free ram - label chip value
        final View[] luxSegs = {                                       // 3-block LUX dashboard bar, reads as levels 0/1/2/3
                view.findViewById(R.id.rtm_chip_lux_seg1), view.findViewById(R.id.rtm_chip_lux_seg2),
                view.findViewById(R.id.rtm_chip_lux_seg3),
        };
        final View[] rssiBars = {                                      // 5-bar WiFi-style signal icon
                view.findViewById(R.id.rtm_chip_rssi_b1), view.findViewById(R.id.rtm_chip_rssi_b2),
                view.findViewById(R.id.rtm_chip_rssi_b3), view.findViewById(R.id.rtm_chip_rssi_b4),
                view.findViewById(R.id.rtm_chip_rssi_b5),
        };
        TextView ago      = view.findViewById(R.id.rtm_ago);           // "Nms ago" ticker

        _setPillState(pillTv, nameTv, false); _setPillState(pillCom, nameCom, false); _setPillState(pillBed, nameBed, false); // start "off" until the first frame arrives
        _setSegBar(luxSegs, 0); _setSegBar(rssiBars, 0);                 // start fully dim until the first frame arrives

        // -- interval tab row -----------------------------------------
        final TextView[] tabLbl = {                                     // index-parallel to REALTIME_INTERVAL_TAB_MS
                view.findViewById(R.id.rtm_iv_lbl_off), view.findViewById(R.id.rtm_iv_lbl_300),
                view.findViewById(R.id.rtm_iv_lbl_500), view.findViewById(R.id.rtm_iv_lbl_1000),
                view.findViewById(R.id.rtm_iv_lbl_1500), view.findViewById(R.id.rtm_iv_lbl_2000),
                view.findViewById(R.id.rtm_iv_lbl_3000), view.findViewById(R.id.rtm_iv_lbl_4000),
        };
        final View[] tabUl = {
                view.findViewById(R.id.rtm_iv_ul_off), view.findViewById(R.id.rtm_iv_ul_300),
                view.findViewById(R.id.rtm_iv_ul_500), view.findViewById(R.id.rtm_iv_ul_1000),
                view.findViewById(R.id.rtm_iv_ul_1500), view.findViewById(R.id.rtm_iv_ul_2000),
                view.findViewById(R.id.rtm_iv_ul_3000), view.findViewById(R.id.rtm_iv_ul_4000),
        };
        final View[] tabRow = {
                view.findViewById(R.id.rtm_iv_off), view.findViewById(R.id.rtm_iv_300),
                view.findViewById(R.id.rtm_iv_500), view.findViewById(R.id.rtm_iv_1000),
                view.findViewById(R.id.rtm_iv_1500), view.findViewById(R.id.rtm_iv_2000),
                view.findViewById(R.id.rtm_iv_3000), view.findViewById(R.id.rtm_iv_4000),
        };

        // Mutable current interval + armed state, read fresh by rearmTick on
        // every tick - switching tabs takes effect immediately (see
        // _selectIntervalTab()), no need to cancel/restart by hand.
        final int[] intervalMs = { REALTIME_INTERVAL_TAB_MS[REALTIME_INTERVAL_DEFAULT_TAB] };
        final boolean[] armed = { true };                                // false while OFF is selected

        // elapsedRealtime() of the most recent frame, 0 = none received yet this
        // popup session - boxed in a 1-element array so the tick Runnable below
        // (a non-final local otherwise can't be) can read/update it.
        final long[] lastFrameUptime = { 0 };                           // last-frame timestamp, for the "Nms ago" ticker
        final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper()); // drives both periodic tasks below

        LiveMonitorBridge.Listener listener = p -> runOnUiThread(() -> { // fires on whatever thread the frame arrived on - hop to the UI thread
            lastFrameUptime[0] = android.os.SystemClock.elapsedRealtime(); // stamp this frame's arrival

            _setPillState(pillTv, nameTv, p.tv_pin_state != 0);           // debounced TV state
            _setPillState(pillCom, nameCom, p.motion_com != 0);           // raw COM motion pin
            _setPillState(pillBed, nameBed, p.motion_bed != 0);           // raw BED motion pin

            // rssi_dbm is generated-decoded as unsigned 0-255 (a known
            // pre-existing quirk - the generator doesn't sign-extend i8
            // fields on this side, see WidgetStatusFetcher._fromPayload()'s
            // own comment on temp_c for the same issue) - re-sign it the
            // same way a raw byte cast would.
            int rssi = (byte) p.rssi_dbm;                                 // re-signed dBm value
            chipPin.setText(String.valueOf(p.tv_pin_raw));
            chipLux.setText(p.light_raw + "/" + p.light_bracket);
            chipRssi.setText(String.valueOf(rssi));
            chipRam.setText(String.valueOf(p.free_ram));                  // each chip keeps its last value until the next genuine frame

            _setSegBar(luxSegs, p.light_bracket - 1);                     // bracket is 1..4 (Lisens.cpp) - shift to a 0..3 level reading
            _setSegBar(rssiBars, _rssiBarCount(rssi));                    // lit count = signal strength, 0..5
        });
        LiveMonitorBridge.register(listener);                           // start receiving frames

        Runnable rearmTick = new Runnable() {                           // periodic re-arm, keeps the board's ~5s lease from expiring
            @Override public void run() {
                if (!armed[0]) return;                                    // OFF selected - stop rescheduling until a preset is picked again
                DATAs.sendLiveMonitor(true);                              // re-arm
                handler.postDelayed(this, intervalMs[0]);                // re-read every tick - a live interval switch takes effect right here
            }
        };

        for (int i = 0; i < tabRow.length; i++) {                        // wire up all 8 tabs to the same handler, by index
            final int idx = i;
            tabRow[i].setOnClickListener(v -> _selectIntervalTab(idx, tabLbl, tabUl, REALTIME_INTERVAL_TAB_MS, intervalMs, armed, handler, rearmTick));
        }
        _paintIntervalTabs(REALTIME_INTERVAL_DEFAULT_TAB, tabLbl, tabUl); // initial visual state - the arm/schedule below handles the actual streaming
        Runnable agoTick = new Runnable() {                              // periodic "Nms ago" refresh, independent of frame arrival
            @Override public void run() {
                if (lastFrameUptime[0] != 0) {                            // at least one frame has arrived this session
                    ago.setText((android.os.SystemClock.elapsedRealtime() - lastFrameUptime[0]) + "ms ago"); // shared - all fields arrive in one frame
                }
                handler.postDelayed(this, 300);                          // fine-grained enough to feel "live" without being wasteful
            }
        };

        dialog.setOnDismissListener(d -> {                              // fires on close, however it happens (✕, outside-tap, back button)
            handler.removeCallbacksAndMessages(null);                    // stop both periodic tasks
            LiveMonitorBridge.unregister(listener);                     // stop receiving frames
            DATAs.sendLiveMonitor(false);                                // disarm immediately rather than waiting out the lease
        });
        view.findViewById(R.id.rtm_close).setOnClickListener(v -> dialog.dismiss()); // explicit close glyph

        dialog.setCanceledOnTouchOutside(true);                         // allow dismissing by tapping outside
        dialog.show();                                                   // display the dialog

        int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.86); // same width convention as _Debug()
        dialog.getWindow().setLayout(w, android.view.WindowManager.LayoutParams.WRAP_CONTENT); // size the dialog window
        dialog.getWindow().setBackgroundDrawableResource(
                android.R.color.transparent);                           // transparent window chrome (the view supplies its own bg)

        DATAs.sendLiveMonitor(true);                                     // initial arm
        handler.postDelayed(rearmTick, intervalMs[0]);                  // start the re-arm cycle
        handler.postDelayed(agoTick, 300);                               // start the "Nms ago" ticker
    }

    /** Repaints the DBG > REALTIME interval tab row: bright label + accent underline for {@code idx}, muted label + invisible underline for the rest. Pure visual - see _selectIntervalTab() for the arm/reschedule side. */
    private void _paintIntervalTabs(int idx, TextView[] tabLbl, View[] tabUl) {
        int bright = ThemeManager.getColor(this, R.color.contrast_text_light);
        int muted  = ThemeManager.getColor(this, R.color.text_muted_grey);
        int accent = ThemeManager.getColor(this, R.color.colorAccent);
        for (int i = 0; i < tabLbl.length; i++) {
            boolean active = (i == idx);
            tabLbl[i].setTextColor(active ? bright : muted);
            tabUl[i].setBackgroundColor(active ? accent : android.graphics.Color.TRANSPARENT);
        }
    }

    /**
     * Handles a tap on one of the DBG > REALTIME interval tabs: repaints
     * the row (see _paintIntervalTabs()) and either disarms the stream
     * (idx's ms is 0, i.e. OFF - the popup stays open, pills/chips just
     * keep showing their last values) or adopts the new interval and
     * re-arms/reschedules immediately, the same "takes effect right now"
     * behaviour as switching between two non-OFF presets.
     *
     * @returns void — updates tab colors and the live-monitor stream as a side effect.
     */
    private void _selectIntervalTab(int idx, TextView[] tabLbl, View[] tabUl, int[] tabValuesMs,
            int[] intervalMs, boolean[] armed, android.os.Handler handler, Runnable rearmTick) {
        _paintIntervalTabs(idx, tabLbl, tabUl);
        handler.removeCallbacks(rearmTick);                              // avoid double-scheduling if a cycle was already pending
        int ms = tabValuesMs[idx];
        if (ms == 0) {                                                   // OFF
            armed[0] = false;
            DATAs.sendLiveMonitor(false);                                 // disarm immediately rather than waiting out the lease
        } else {
            intervalMs[0] = ms;
            armed[0] = true;
            DATAs.sendLiveMonitor(true);                                  // immediate re-arm, same as the initial open
            handler.postDelayed(rearmTick, ms);
        }
    }

    /**
     * Sends one DIAG_HEALTH request and logs it - shared by the pinned
     * HEALTH row and every real grid cell so the toast/console/DIFFUSER-
     * history side effects live in exactly one place.
     *
     * @param category Index into SET.SET_Debug (0 = HEALTH).
     * @returns void — sends the request and logs it as a side effect.
     */
    private void _fireDebug(int category) {                            // sends + logs one DIAG_HEALTH request
        DATAs.sendDebug(category);                                      // send the real diagnostic-dump request
        _Toast(" DEBUG  {" + SET.SET_Debug[category] + "}");           // confirm to the user
        _Console(false, "►►",
                "DEBUG -> {{#C}" + SET.SET_Debug[category] + "{##}}"); // log the request
        _Console(false, "", "");                                        // blank spacer line

        // DIFFUSER debug also pulls the full refill-cycle history (Dh) -
        // SmartTV never caches that on its own (see DIF::RelayHistoryToApp()),
        // so the regular debug dump alone only has the accum/avg/count
        // summary; this is the only way to see the actual per-cycle
        // breakdown from the app. Reply lands in applyDiffuserHistory().
        if ("DIFFUSER".equals(SET.SET_Debug[category])) {              // this cell is specifically the DIFFUSER category
            DATAs.sendDiffuserHistory();                                 // also pull the full refill-cycle history
        }
    }

    /**
     * Repaints every debug-dialog tab pill for the current debugActiveTab -
     * the selected pill gets its tab's accent fill + near-white text,
     * every other pill goes flat/muted. Same "intensity ramp" idea as
     * _renderSegmentState(), one state instead of three.
     *
     * @param tabViews The tab pills, index-parallel to DEBUG_TAB_NAME.
     * @returns void — repaints the tab strip as a side effect.
     */
    private void _renderDebugTabs(TextView[] tabViews) {                // repaints the tab strip for the active selection
        int radius = (int) (14 * getResources().getDisplayMetrics().density); // pill corner radius (fully rounded)
        int mutedText = ThemeManager.getColor(this, R.color.skbar_upper_text); // muted text for inactive pills
        for (int t = 0; t < tabViews.length; t++) {                      // walk every pill
            int color = ThemeManager.getColor(this, DEBUG_TAB_COLOR[t]); // this tab's accent color
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable(); // this pill's background
            bg.setCornerRadius(radius);                                  // fully rounded pill
            if (t == debugActiveTab) {                                   // the selected pill
                bg.setColor(android.graphics.Color.argb(40,
                        android.graphics.Color.red(color), android.graphics.Color.green(color), android.graphics.Color.blue(color))); // low-alpha accent fill
                bg.setStroke((int) (1 * getResources().getDisplayMetrics().density), color); // accent outline
                tabViews[t].setTextColor(ThemeManager.getColor(this, R.color.contrast_text_light)); // near-white text
            } else {                                                     // an inactive pill
                bg.setColor(android.graphics.Color.TRANSPARENT);         // no fill
                tabViews[t].setTextColor(mutedText);                     // muted text
            }
            tabViews[t].setBackground(bg);                              // apply this pill's background
        }
    }

    /**
     * Adapter for the 2-column debug grid, filtered to whichever tab is
     * active (debugActiveTab) - real SET_Debug categories 1-15 grouped by
     * SET.SET_DebugFlagGroup[category-1], or (for DEBUG_TAB_TOOLS) the 5
     * virtual toggle/action cells appended after SET_Debug[]: TELNET
     * ON/OFF and MQTT LOG ON/OFF (both app-side only, never sent to the
     * Arduino as a wire command - see _TelnetSetEnabled() /
     * _MqttLogSetEnabled()), TV TELNET ON/OFF, which DOES send a wire
     * command (SET_TELNET_ENABLE) to remotely toggle the SmartTV's own
     * telnet server - see _SmartTvTelnetSetEnabled() - MQTT CRED, which
     * reopens the cloud credentials dialog on demand, and LOG FLAGS, which
     * opens the runtime debug-flags popup. HEALTH (category 0) is never a
     * cell here - it's the pinned row above the tabs.
     */
    private class DebugGridAdapter extends BaseAdapter {               // backs the tab-filtered 2-column debug grid
        private final List<Integer> cells = new ArrayList<>();          // visible cells for the active tab - real SET_Debug index, or SET_Debug.length+[0-4] for a virtual cell

        /**
         * Recomputes which cells belong to debugActiveTab and refreshes
         * the grid. Called on every tab switch and on first bind.
         * @returns void — rebuilds `cells` and calls notifyDataSetChanged() as a side effect.
         */
        void rebuild() {                                                 // recomputes the visible cell list for the active tab
            cells.clear();                                               // drop the previous tab's cells
            if (debugActiveTab == DEBUG_TAB_TOOLS) {                    // TOOLS tab - the 5 virtual cells
                for (int i = 0; i < 5; i++) cells.add(SET.SET_Debug.length + i); // append each virtual cell's index
            } else {                                                     // a real category tab
                for (int cat = 1; cat < SET.SET_Debug.length; cat++) {  // walk every real category (HEALTH excluded, it's pinned)
                    if (SET.SET_DebugFlagGroup[cat - 1] == debugActiveTab) cells.add(cat); // only this tab's categories
                }
            }
            notifyDataSetChanged();                                     // refresh the grid for the new cell list
        }

        /**
         * Returns the underlying cell index (real SET_Debug index, or a
         * virtual tool index >= SET_Debug.length) for a visible grid
         * position - what the item click listener needs to know which
         * cell was actually tapped.
         * @param position Visible grid position.
         * @returns The underlying cell index at that position.
         */
        int cellAt(int position) { return cells.get(position); }        // visible position -> underlying cell index

        /** @returns Number of cells visible in the active tab. */
        @Override public int getCount()             { return cells.size(); } // cell count for the active tab only
        /**
         * Returns the label for a given visible cell, real or virtual.
         * @param i Visible grid position.
         * @returns The cell's label string.
         */
        @Override public Object getItem(int i)      {                  // returns the label for a given visible cell
            int cellIndex = cells.get(i);                                // underlying cell index
            if (cellIndex == SET.SET_Debug.length)     return "TELNET";        // virtual TELNET cell label
            if (cellIndex == SET.SET_Debug.length + 1) return "MQTT LOG";      // virtual MQTT LOG cell label
            if (cellIndex == SET.SET_Debug.length + 2) return "TV TELNET";     // virtual TV TELNET cell label
            if (cellIndex == SET.SET_Debug.length + 3) return "MQTT CRED";     // virtual MQTT CRED cell label
            if (cellIndex == SET.SET_Debug.length + 4) return "LOG FLAGS";     // virtual LOG FLAGS cell label
            return SET.SET_Debug[cellIndex];                            // real debug-category label
        }
        /**
         * Returns the stable row id for a cell (its underlying cell index).
         * @param i Visible grid position.
         * @returns The cell's underlying cell index, used as its stable id.
         */
        @Override public long getItemId(int i)      { return cells.get(i); } // stable id = underlying cell index

        /**
         * Builds/recycles and binds one grid cell view.
         *
         * @param position    Visible grid position (0..getCount()-1).
         * @param convertView Recycled view to reuse, or null for a fresh inflate.
         * @param parent      Parent ViewGroup, per adapter contract.
         * @returns The bound cell view.
         */
        @Override
        public View getView(int position, View convertView, ViewGroup parent) { // builds/recycles + binds one grid cell
            if (convertView == null) {                                  // no recyclable view available
                convertView = getLayoutInflater()
                        .inflate(R.layout.lay_debug_item, parent, false); // inflate a fresh cell layout
            }
            int cellIndex = cells.get(position);                        // underlying cell index for this visible position

            // Cells are created/recycled here only - never reached by anyone's
            // applyThemeColors(), so paint them on every bind instead.
            android.graphics.drawable.Drawable cellBg = convertView.getBackground(); // the cell's background drawable
            if (cellBg instanceof android.graphics.drawable.GradientDrawable) { // only re-tint if it's the expected type
                ((android.graphics.drawable.GradientDrawable) cellBg.mutate())
                        .setColor(ThemeManager.getColor(MainActivity.this, R.color.debug_cell_bg)); // apply the themed fill
            }
            TextView name = convertView.findViewById(R.id.dbg_name);   // cell name label
            TextView sub  = convertView.findViewById(R.id.dbg_sub);    // cell subtitle label
            TextView icon = convertView.findViewById(R.id.dbg_icon);   // cell icon glyph
            name.setTextColor(ThemeManager.getColor(MainActivity.this, R.color.text_default)); // theme the name label
            sub.setTextColor(ThemeManager.getColor(MainActivity.this, R.color.text_muted_grey)); // theme the subtitle label

            if (cellIndex == SET.SET_Debug.length) {          // virtual TELNET cell
                icon.setText("🖥️");           // 🖥️
                name.setText("TELNET");                                  // cell name
                sub.setText(telnetEnabled ? "console ON" : "console OFF"); // live state subtitle
                sub.setTextColor(telnetEnabled
                        ? ThemeManager.getColor(MainActivity.this, R.color.telnet_status_connected)
                        : ThemeManager.getColor(MainActivity.this, R.color.telnet_status_error)); // tint by live state
            } else if (cellIndex == SET.SET_Debug.length + 1) { // virtual MQTT LOG cell
                icon.setText("📡");                  // 📡
                name.setText("MQTT LOG");                                // cell name
                sub.setText(mqttLogEnabled ? "trace ON" : "trace OFF"); // live state subtitle
                sub.setTextColor(mqttLogEnabled
                        ? ThemeManager.getColor(MainActivity.this, R.color.telnet_status_connected)
                        : ThemeManager.getColor(MainActivity.this, R.color.telnet_status_error)); // tint by live state
            } else if (cellIndex == SET.SET_Debug.length + 2) { // virtual TV TELNET cell
                icon.setText("📺");                  // 📺
                name.setText("TV TELNET");                               // cell name
                sub.setText(smarttvTelnetOn ? "server ON" : "server OFF"); // live state subtitle
                sub.setTextColor(smarttvTelnetOn
                        ? ThemeManager.getColor(MainActivity.this, R.color.telnet_status_connected)
                        : ThemeManager.getColor(MainActivity.this, R.color.telnet_status_error)); // tint by live state
            } else if (cellIndex == SET.SET_Debug.length + 3) { // virtual MQTT CRED cell
                icon.setText("🔑");                  // 🔑
                name.setText("MQTT CRED");                               // cell name
                boolean has = MQTT != null && MQTT.hasCredentials();    // whether a pair is currently cached
                sub.setText(has ? "saved" : "none saved");              // live state subtitle
                sub.setTextColor(has
                        ? ThemeManager.getColor(MainActivity.this, R.color.telnet_status_connected)
                        : ThemeManager.getColor(MainActivity.this, R.color.telnet_status_error)); // tint by live state
            } else if (cellIndex == SET.SET_Debug.length + 4) { // virtual LOG FLAGS cell
                icon.setText("🪵");                  // 🪵
                name.setText("LOG FLAGS");                               // cell name
                int liveCount = Integer.bitCount(debugNormalMask) + Integer.bitCount(debugVerboseMask); // total live tiers across all modules
                sub.setText(liveCount > 0 ? liveCount + " tier(s) on" : "all off"); // live state subtitle
                sub.setTextColor(liveCount > 0
                        ? ThemeManager.getColor(MainActivity.this, R.color.telnet_status_connected)
                        : ThemeManager.getColor(MainActivity.this, R.color.text_muted_grey)); // tint by live state
            } else {                                                     // a real SET_Debug cell
                // SET_Debug drives this adapter's cell universe, so the icon/subtitle
                // tables can fall short if only one of the three is extended. Degrade
                // to a blank cell instead of taking the whole dialog down.
                name.setText(SET.SET_Debug[cellIndex]);                  // real debug-category label
                icon.setText(cellIndex < SET.SET_DebugIcon.length ? SET.SET_DebugIcon[cellIndex] : ""); // icon, or blank if the table is short
                sub.setText(cellIndex < SET.SET_DebugSub.length  ? SET.SET_DebugSub[cellIndex]  : "");  // subtitle, or blank if the table is short
            }
            return convertView;                                        // return the bound cell view
        }
    }

    /* ====================================================== */
    /*  Runtime debug/verbose flags popup (DebugConfig.h)      */
    /* ====================================================== */

    /** Group id -> accent color resource, index-parallel to the 0..3 ids used by SET.SET_DebugFlagGroup. */
    private static final int[] DEBUG_FLAG_GROUP_COLOR = {
        R.color.dbgflag_group_network, R.color.dbgflag_group_visual,
        R.color.dbgflag_group_sensor, R.color.dbgflag_group_system
    };                                                                  // group id -> accent color resource lookup table
    /** Group id -> section header label, same order as DEBUG_FLAG_GROUP_COLOR. */
    private static final String[] DEBUG_FLAG_GROUP_NAME = { "NETWORK", "VISUAL", "SENSOR", "SYSTEM" }; // group id -> header label lookup table

    /**
     * Debug dialog's tab strip - the same 4 groups as LOG FLAGS
     * (DEBUG_FLAG_GROUP_NAME/COLOR, so one grouping never drifts from the
     * other) plus a 5th TOOLS tab for the toggle/action cells that aren't
     * SET_Debug categories at all (TELNET/MQTT LOG/TV TELNET toggles,
     * MQTT CREDS dialog, LOG FLAGS popup). DEBUG_TAB_TOOLS is this last
     * tab's index - deliberately one past the last real group id.
     */
    private static final int DEBUG_TAB_TOOLS = DEBUG_FLAG_GROUP_NAME.length; // tools tab's index (4)
    private static final String[] DEBUG_TAB_NAME;                       // tab index -> label, real groups + TOOLS
    private static final int[] DEBUG_TAB_COLOR;                         // tab index -> accent color resource, real groups + TOOLS
    static {
        DEBUG_TAB_NAME  = java.util.Arrays.copyOf(DEBUG_FLAG_GROUP_NAME, DEBUG_TAB_TOOLS + 1);
        DEBUG_TAB_COLOR = java.util.Arrays.copyOf(DEBUG_FLAG_GROUP_COLOR, DEBUG_TAB_TOOLS + 1);
        DEBUG_TAB_NAME[DEBUG_TAB_TOOLS]  = "TOOLS";                     // 5th tab's label
        DEBUG_TAB_COLOR[DEBUG_TAB_TOOLS] = R.color.skbar_settings_title; // 5th tab's accent (no dedicated dbgflag_group_* color)
    }

    /** Segment labels/state indices for the LOG FLAGS popup's per-module control - OFF=0 (normal=false,verbose=false), NORMAL=1 (normal=true,verbose=false), VERBOSE=2 (normal=true,verbose=true). Only 3 states are reachable by construction, unlike the old two-independent-checkboxes design which could show "verbose on, normal off". */
    private static final String[] DEBUG_FLAG_SEGMENT_LABEL = { "off", "norm", "verb" }; // segment index -> display label

    /**
     * Builds and shows the "LOG FLAGS" popup: one row per SmartTV
     * DebugConfig.h module, each with a 3-way OFF/NORM/VERB segmented
     * control (one tap target, not two independent checkboxes - see
     * DEBUG_FLAG_SEGMENT_LABEL), clustered into 4 colorized groups
     * (NETWORK/VISUAL/SENSOR/SYSTEM - see SET.SET_DebugFlagGroup) so the
     * 15-module list reads as clusters instead of one flat wall of rows.
     *
     * Built programmatically (no XML layout) since the row count/grouping
     * is data-driven off SET.SET_DebugFlagModule. Queries the board for
     * its current masks on open (DEBUG_FLAGS_QUERY) - rows show the
     * last-cached state immediately, then correct themselves once the
     * reply lands (applyDebugFlags()).
     *
     * Called by: DebugGridAdapter's "LOG FLAGS" cell.
     *
     * @returns void — builds and shows the LOG FLAGS popup as a side effect.
     */
    private void _showDebugFlagsPopup() {                              // builds and shows the LOG FLAGS popup
        int n = SET.SET_DebugFlagModule.length;                        // total module count
        debugFlagsSegments = new TextView[n][];                        // one segmented-control array per module

        int padH = (int) (16 * getResources().getDisplayMetrics().density); // horizontal padding, dp-scaled
        int padV = (int) (8  * getResources().getDisplayMetrics().density); // vertical padding, dp-scaled
        int rowPadV = (int) (6 * getResources().getDisplayMetrics().density); // per-row vertical padding, dp-scaled

        LinearLayout root = new LinearLayout(this);                    // popup body container
        root.setOrientation(LinearLayout.VERTICAL);                    // stack groups vertically
        root.setPadding(padH, padV, padH, padV);                       // apply uniform padding
        float rootCornerRadius = 16 * getResources().getDisplayMetrics().density; // rounded-corner radius, dp-scaled
        android.graphics.drawable.GradientDrawable rootBg = new android.graphics.drawable.GradientDrawable(); // popup background
        rootBg.setColor(ThemeManager.getColor(this, R.color.dbgflag_row_bg)); // themed fill
        rootBg.setCornerRadius(rootCornerRadius);                       // rounded corners
        root.setBackground(rootBg);                                     // apply the background
        root.setClipToOutline(true);                                   // clip children to the rounded corners

        TextView title = new TextView(this);                            // popup title label
        title.setText("LOG FLAGS");                                     // title text
        title.setTextColor(ThemeManager.getColor(this, R.color.text_muted_grey)); // themed color
        title.setTextSize(12);                                          // small title text
        title.setPadding(0, 0, 0, padV);                                // space below the title
        root.addView(title);                                            // add the title

        for (int g = 0; g < DEBUG_FLAG_GROUP_NAME.length; g++) {        // walk each of the 4 groups
            TextView header = new TextView(this);                       // group section header label
            header.setText(DEBUG_FLAG_GROUP_NAME[g]);                   // header text
            header.setTextColor(ThemeManager.getColor(this, DEBUG_FLAG_GROUP_COLOR[g])); // group-colored header
            header.setTextSize(11);                                    // small header text
            header.setTypeface(header.getTypeface(), android.graphics.Typeface.BOLD); // bold header
            header.setPadding(0, padV, 0, (int) (2 * getResources().getDisplayMetrics().density)); // header padding
            root.addView(header);                                       // add the header

            int groupColor = ThemeManager.getColor(this, DEBUG_FLAG_GROUP_COLOR[g]); // resolved group accent color
            int rowTint = android.graphics.Color.argb(28,
                    android.graphics.Color.red(groupColor),
                    android.graphics.Color.green(groupColor),
                    android.graphics.Color.blue(groupColor));           // faint group-tinted row background

            for (int i = 0; i < n; i++) {                                // walk every module
                if (SET.SET_DebugFlagGroup[i] != g) continue;           // only rows belonging to this group
                final int moduleIndex = i;                               // captured for the click listener below

                LinearLayout row = new LinearLayout(this);              // one module's row container
                row.setOrientation(LinearLayout.HORIZONTAL);            // label + segmented control side by side
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);   // vertically center the row's children
                row.setPadding(padH / 2, rowPadV, padH / 2, rowPadV);   // row padding
                row.setBackgroundColor(rowTint);                        // faint group-tinted background
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // row layout params
                rowLp.topMargin = (int) (2 * getResources().getDisplayMetrics().density); // small gap above each row
                row.setLayoutParams(rowLp);                              // apply the layout params

                TextView label = new TextView(this);                    // module name label
                label.setText(SET.SET_DebugFlagModule[i]);              // module name text
                label.setTextColor(ThemeManager.getColor(this, R.color.text_default)); // themed text color
                label.setTextSize(13);                                  // label text size
                LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f); // expand to fill remaining row width
                row.addView(label, labelLp);                            // add the label

                final TextView[] segs = _buildSegmentedControl(groupColor); // build the {off,norm,verb} tap targets
                for (int s = 0; s < segs.length; s++) {                  // wire each segment's tap handler
                    final int state = s;                                  // captured segment state for the listener
                    segs[s].setOnClickListener(v -> {                    // tap handler for this segment
                        boolean normal  = state >= 1;                     // normal tier on for state 1 and 2
                        boolean verbose = state >= 2;                     // verbose tier on for state 2 only
                        _renderSegmentState(segs, state, groupColor);   // optimistic - confirmed/corrected by the next TELEM_DEBUG_FLAGS reply
                        DATAs.sendDebugFlags(moduleIndex, normal, verbose); // send the new tier to the board
                    });
                    row.addView(segs[s]);                                 // add this segment to the row
                }
                int initialState = ((debugVerboseMask >> moduleIndex) & 1) != 0 ? 2
                        : (((debugNormalMask >> moduleIndex) & 1) != 0 ? 1 : 0); // derive the starting state from the cached masks
                _renderSegmentState(segs, initialState, groupColor);    // paint the initial state
                debugFlagsSegments[moduleIndex] = segs;                 // remember this row's segments for live refresh

                root.addView(row);                                       // add the completed row
            }
        }

        ScrollView scroll = new ScrollView(this);                       // scrollable wrapper for the (potentially long) list
        scroll.addView(root);                                           // wrap the root content

        AlertDialog.Builder builder = new AlertDialog.Builder(this);   // dialog builder
        builder.setView(scroll);                                        // attach the scrollable content
        AlertDialog alert = builder.create();                           // build the dialog
        alert.setCanceledOnTouchOutside(true);                          // allow dismissing by tapping outside
        alert.setOnDismissListener(d -> debugFlagsSegments = null);    // drop the live-refresh refs once closed
        alert.show();                                                   // display the dialog

        int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.86); // 86% of screen width
        alert.getWindow().setLayout(w, android.view.WindowManager.LayoutParams.WRAP_CONTENT); // size the dialog window
        alert.getWindow().setBackgroundDrawableResource(android.R.color.transparent); // transparent window chrome

        DATAs.sendDebugFlagsQuery();                                    // request the board's current live masks
    }

    /**
     * Builds one module row's {off, norm, verb} tap targets, styling applied by _renderSegmentState().
     *
     * @param groupColor Accent color for this module's group.
     * @returns TextView[] of the three segment tap targets.
     */
    private TextView[] _buildSegmentedControl(int groupColor) {        // builds the {off,norm,verb} tap targets for one row
        int padH = (int) (10 * getResources().getDisplayMetrics().density); // horizontal segment padding
        int padV = (int) (4  * getResources().getDisplayMetrics().density); // vertical segment padding
        TextView[] segs = new TextView[DEBUG_FLAG_SEGMENT_LABEL.length]; // one TextView per segment
        for (int s = 0; s < segs.length; s++) {                          // build each segment
            TextView t = new TextView(this);                             // this segment's tap target
            t.setText(DEBUG_FLAG_SEGMENT_LABEL[s]);                      // segment label text
            t.setTextSize(10);                                          // small segment text
            t.setPadding(padH, padV, padH, padV);                       // segment padding
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT); // wrap-content sizing
            if (s > 0) lp.leftMargin = (int) (2 * getResources().getDisplayMetrics().density); // small gap between segments
            t.setLayoutParams(lp);                                       // apply the layout params
            segs[s] = t;                                                 // store this segment
        }
        return segs;                                                    // return the three tap targets
    }

    /**
     * Highlights segs[state], dims the other two. state 0=off (neutral grey
     * fill), 1=normal (group color at low alpha, group-colored text),
     * 2=verbose (group color at higher alpha, near-white text) - a visible
     * intensity ramp instead of an arbitrary color per state.
     *
     * @param segs       The three segment TextViews for one row.
     * @param state      Active state, 0=off, 1=normal, 2=verbose.
     * @param groupColor Accent color for this module's group.
     * @returns void — repaints the segmented control as a side effect.
     */
    private void _renderSegmentState(TextView[] segs, int state, int groupColor) { // repaints a row's segmented control for one state
        int radius = (int) (5 * getResources().getDisplayMetrics().density); // segment corner radius
        int mutedText = ThemeManager.getColor(this, R.color.text_muted_grey); // muted text color for inactive segments
        for (int s = 0; s < segs.length; s++) {                          // walk all three segments
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable(); // this segment's background
            bg.setCornerRadius(radius);                                  // rounded corners
            if (s != state) {                                            // not the active segment
                bg.setColor(android.graphics.Color.TRANSPARENT);         // no fill
                segs[s].setTextColor(mutedText);                         // muted text
            } else if (state == 0) {                                     // active segment, OFF state
                bg.setColor(0xFF33312C);                                 // neutral dark grey fill
                segs[s].setTextColor(mutedText);                         // muted text
            } else if (state == 1) {                                     // active segment, NORMAL state
                bg.setColor(android.graphics.Color.argb(70,
                        android.graphics.Color.red(groupColor), android.graphics.Color.green(groupColor), android.graphics.Color.blue(groupColor))); // low-alpha group color fill
                segs[s].setTextColor(groupColor);                        // group-colored text
            } else {                                                     // active segment, VERBOSE state
                bg.setColor(android.graphics.Color.argb(190,
                        android.graphics.Color.red(groupColor), android.graphics.Color.green(groupColor), android.graphics.Color.blue(groupColor))); // high-alpha group color fill
                segs[s].setTextColor(0xFFF2F2EE);                        // near-white text for maximum contrast
            }
            segs[s].setBackground(bg);                                  // apply this segment's background
        }
    }

    /**
     * Applies a fresh TELEM_DEBUG_FLAGS reply: caches the masks (used to
     * seed the popup's segmented controls next time it opens, and the
     * "LOG FLAGS" grid cell's subtitle) and, if the popup is currently
     * open, live-refreshes each row's highlighted segment to match.
     *
     * Called by: DataReceive._recvDebugFlags() (TELEM_DEBUG_FLAGS).
     *
     * @param normalMask  Bitmask of modules with the normal tier on.
     * @param verboseMask Bitmask of modules with the verbose tier on.
     * @returns void — caches the masks and live-refreshes the popup as a side effect.
     */
    public void applyDebugFlags(int normalMask, int verboseMask) {     // applies a fresh debug-flags reply from the board
        debugNormalMask = normalMask;                                   // cache the normal-tier mask
        debugVerboseMask = verboseMask;                                 // cache the verbose-tier mask
        if (debugFlagsSegments == null) return;                        // popup isn't open - nothing to live-refresh
        for (int i = 0; i < debugFlagsSegments.length; i++) {           // walk every module row
            if (debugFlagsSegments[i] == null) continue;                // this module's row wasn't built (shouldn't happen)
            int state = ((verboseMask >> i) & 1) != 0 ? 2 : (((normalMask >> i) & 1) != 0 ? 1 : 0); // derive this module's state
            int groupColor = ThemeManager.getColor(this, DEBUG_FLAG_GROUP_COLOR[SET.SET_DebugFlagGroup[i]]); // this module's group accent color
            _renderSegmentState(debugFlagsSegments[i], state, groupColor); // repaint the row to match
        }
    }

    /* ====================================================== */
    /*  Console / Debug log                                   */
    /* ====================================================== */

    /**
     * Prepend a formatted message to the debug console.
     * Colour tags in the message are converted to HTML spans.
     *
     * @param rcv      true = received from Arduino (tag coloured green),
     *                 false = sent by app (tag coloured white)
     * @param tag      Short prefix shown in colour, e.g. "◄◄" or "►►"
     * @param message  Message body; supports colour tags:
     *                 {#R} red  {#G} green  {#B} blue  {#Y} yellow
     *                 {#C} cyan {#M} magenta {#O} orange {#W} white
     *                 {##} ends the colour span
     * @returns void — appends the formatted line to the console as a side effect.
     */
    public void _Console(boolean rcv, String tag, String message) {    // appends a formatted line to the app-side console
        // The arrows carried the direction but named no module, which left the
        // source column saying nothing useful. Label the two app-side channels
        // instead - [APP] for anything the device reported back, [CMD] for what
        // we sent - and keep the old green/white tint to show the direction.
        String label = rcv ? "{#G}[APP]{##}" : "{#W}[CMD]{##}";        // direction label, green for received, white for sent
        _TermAppend(ConsoleAdapter.LVL_LOCAL, ConsoleAdapter.SRC_LOCAL, label, message); // append the formatted line
    }

    /**
     * Append one framed log line received from the Arduino.
     *
     * Called by DATAr._recvMsg() once the '*' envelope has been decoded. Any
     * hole in the seq run is reported first, as its own WRN line, so a lost
     * datagram is visible instead of silently missing.
     *
     * @param level  APP_LogLevel (ConsoleAdapter.LVL_*).
     * @param source APP_LogSource id, 0..15.
     * @param seq    Rolling packet seq, 0..255.
     * @param text   Message body; [tokens] render as value chips.
     * @returns void — appends the log line (and any gap warning) as a side effect.
     */
    public void _ConsoleLog(int level, int source, int seq, String text) { // appends one framed log line from the Arduino
        if (lastLogSeq >= 0) {                                          // we have a previous seq to compare against
            int lost = ((seq - lastLogSeq) & 0xFF) - 1;                 // number of packets missing between the two seqs
            if (lost > 0) {                                              // a gap was detected
                _TermAppend(ConsoleAdapter.LVL_WRN, ConsoleAdapter.SRC_LOCAL, null,
                        "── [" + lost + "] lines lost ──"); // print a gap-warning line
            }
        }
        lastLogSeq = seq;                                                // remember this seq for the next comparison
        _TermAppend(level, source, null, text);                         // append the actual log line
    }

    /**
     * Forget the seq run - the next packet won't be reported as a gap.
     *
     * @returns void — resets the seq-loss tracker as a side effect.
     */
    public void _ConsoleResetSeq() {                                   // resets the seq-loss tracker
        lastLogSeq = -1;                                                 // forget the last-seen seq
    }

    /**
     * Single append + autoscroll path for every Term line.
     *
     * Only auto-scrolls while termUserScrolledAway is false (see the
     * RV_Console scroll listener in onCreate()). That flag flips true the
     * instant the user starts dragging the list - not once the drag has
     * moved far enough to change the last-visible item - which is what a
     * per-line "was near bottom" recompute here would miss during a fast
     * burst (a debug dump can land 40+ lines within ~1s): each line's own
     * auto-scroll can settle before the user's drag has visibly moved
     * anything, so the old recompute kept reporting "still at the bottom"
     * and snapped the view back under the user's finger on every single
     * line, making scroll-up feel completely blocked.
     *
     * @param level   APP_LogLevel for this line.
     * @param source  APP_LogSource id for this line.
     * @param tag     Optional colored prefix, or null.
     * @param message Message body.
     * @returns void — appends the line and conditionally auto-scrolls as a side effect.
     */
    private void _TermAppend(int level, int source, String tag, String message) { // single append + autoscroll path for every Term line
        int pos = consoleAdapter.appendLog(level, source, tag, message); // append the line, get its new position
        if (pos >= 0 && !termUserScrolledAway) RV_Console.scrollToPosition(pos); // auto-scroll only if the user hasn't taken control
    }

    /**
     * Clear all lines from the debug console.
     *
     * @returns void — clears the console as a side effect.
     */
    public void _Console_Clear() {                                    // clears every line from the debug console
        consoleAdapter.clear();                                         // drop all stored lines
        lastLogSeq = -1;   // fresh run - don't report the next packet as a gap
    }

    /* ====================================================== */
    /*  Toast  (animated overlay – not Android Toast)         */
    /* ====================================================== */

    /**
     * Re-tints this activity's own theme-aware chrome (ConnectInfo label,
     * debug DBG/CLR buttons) and cascades into LEDManager for
     * the LEDS screen - AVLoading/Toast colors are resolved fresh each
     * time they're shown, so they don't need an explicit re-apply here.
     * Called once at startup and again by SettingsManager.applyTheme().
     *
     * @returns void — re-tints Main's own chrome and cascades into LED as a side effect.
     */
    public void applyThemeColors() {                                   // re-tints Main's theme-aware chrome and cascades to LED
        int textColor = ThemeManager.getColor(this, R.color.text_default); // resolved default text color
        if (TEXT_ConnectInfo  != null) TEXT_ConnectInfo.setTextColor(textColor); // theme the connection label
        if (BTN_Debug         != null) BTN_Debug.setTextColor(textColor); // theme the debug button
        if (BTN_ClearConsole  != null) BTN_ClearConsole.setTextColor(textColor); // theme the clear-console button

        ThemeManager.tintFrameStroke(this, BTN_Debug,        R.color.stroke_line_color); // theme the debug button's outline
        ThemeManager.tintFrameStroke(this, BTN_ClearConsole, R.color.stroke_line_color); // theme the clear-console button's outline
        ThemeManager.tintFrameStroke(this, TEXT_ConnectInfo, R.color.stroke_line_color); // theme the connection label's outline

        _updatePageButtonStates(navPageIndex);                          // repaint the footer nav buttons with the new theme

        // Only re-tint the border/text - the fill keeps drifting undisturbed.
        if (dualColorBtnBg != null) {                                   // dual-color button background exists
            float dp = getResources().getDisplayMetrics().density;      // dp-to-px scale factor
            dualColorBtnBg.setStroke(1.5f * dp, ThemeManager.getColor(this, R.color.skbar_settings_title)); // re-theme its border only
        }
        if (BTN_DualColorOpen != null) {                                // dual-color button exists
            BTN_DualColorOpen.setTextColor(ThemeManager.getColor(this, R.color.wheel_label_text)); // re-theme its text
        }

        if (LED != null) LED.applyThemeColors();                       // cascade the theme change into LEDManager
    }

    /**
     * Show a custom animated toast overlay in the app.
     * Slides in from the top, pulses for 2 s, then fades out.
     * If a toast is already showing, it is cancelled first.
     *
     * @param msg  Message to display.
     * @returns void — shows the animated toast overlay as a side effect.
     */
    public void _Toast(String msg) {                                  // shows the custom animated toast overlay
        if (ToastVisible) {                                             // a toast is already showing
            LAY_TOAST.setVisibility(View.GONE);                          // hide it immediately
            ToastHandler.removeCallbacksAndMessages(null);              // cancel its pending auto-hide
        }
        ToastVisible = true;                                            // mark a toast as now showing
        TEXT_ToastView.setText(msg);                                    // set the new message text
        LAY_TOAST.setVisibility(View.VISIBLE);                          // show the toast overlay

        TEXT_ToastView.setTextColor(ThemeManager.getColor(this, R.color.toast_text_color)); // themed text color
        TEXT_ToastView.setTypeface(null, Typeface.BOLD);                // bold text
        TEXT_ToastView.setShadowLayer(2, 1, 1, ThemeManager.getColor(this, R.color.toast_shadow_color)); // drop shadow for legibility

        // Slide in from top
        ObjectAnimator slideIn = ObjectAnimator.ofFloat(
                TEXT_ToastView, "translationY", -500f, 0f);             // slide-in animation, off-screen to resting position
        slideIn.setDuration(1000);                                      // 1s slide-in
        slideIn.start();                                                 // start it

        // Start pulse after slide completes
        slideIn.addListener(new AnimatorListenerAdapter() {             // chain the pulse once the slide-in finishes
            @Override
            public void onAnimationEnd(Animator animation) {            // slide-in complete
                ObjectAnimator pulse = ObjectAnimator.ofFloat(
                        TEXT_ToastView, "alpha", 1f, 0.5f, 1f);          // alpha pulse animation
                pulse.setDuration(1000);                                 // 1s per pulse cycle
                pulse.setRepeatCount(ValueAnimator.INFINITE);           // pulse forever until the toast hides
                pulse.setRepeatMode(ValueAnimator.REVERSE);             // ping-pong between full and half alpha
                pulse.start();                                           // start pulsing
            }
        });

        // Fade out after 2 s
        AlphaAnimation fadeOut = new AlphaAnimation(1f, 0f);            // fade-out animation
        fadeOut.setDuration(500);                                       // 0.5s fade
        fadeOut.setStartOffset(2000);                                   // start 2s after the toast appears
        TEXT_ToastView.startAnimation(fadeOut);                         // apply the fade-out

        // Hide layout after 2.5 s
        ToastHandler.postDelayed(() -> {                                // fully hide + reset state after the fade completes
            LAY_TOAST.setVisibility(View.GONE);                          // hide the overlay
            ToastVisible = false;                                        // mark as no longer showing
        }, 2500);                                                       // matches the fade's start offset + duration
    }

    /* ====================================================== */
    /*  Loading bar  (AVLoadingIndicatorView)                 */
    /* ====================================================== */

    /**
     * Show or hide the animated loading spinner.
     *
     * show=true:  Turns the spinner teal and shows it.
     *             Auto-hides in red after 10 s if never cancelled.
     * show=false: Turns the spinner cyan and hides it immediately.
     *
     * @param show  true = show loading, false = hide loading.
     * @returns void — shows/hides the loading spinner as a side effect.
     */
    public void _LoadingBar(boolean show) {                           // shows or hides the animated loading spinner
        AVLoading_Handler.removeCallbacksAndMessages(null);            // cancel any pending auto-hide timeout
        if (show) {                                                     // showing the spinner
            AVLoading.setIndicatorColor(ThemeManager.getColor(this, R.color.loading_active)); // themed active color
            AVLoading.smoothToShow();                                   // animate it into view
            // Auto-hide with red colour after 10 s (indicates timeout)
            AVLoading_Handler.postDelayed(() -> {                       // schedule the timeout auto-hide
                if (AVLoading.isShown()) {                               // still showing after 10s - treat as a timeout
                    AVLoading.setIndicatorColor(ContextCompat.getColor(this, R.color.loading_timeout)); // switch to the timeout color
                    AVLoading.smoothToHide();                            // animate it away
                }
            }, 10000);                                                  // 10s timeout window
        } else {                                                         // hiding the spinner
            if (AVLoading.isShown()) {                                   // only act if it's actually visible
                AVLoading.setIndicatorColor(ThemeManager.getColor(this, R.color.loading_idle)); // themed idle color
                AVLoading.smoothToHide();                                // animate it away
            }
        }
    }

    /**
     * Stop the spinner tinted to reflect a specific ACK result, so a
     * clamped/blocked/locked/etc. command reads differently at a glance
     * than a plain success. Called from DATAs.ackResolve().
     *
     * @param color  Resolved color, see DataSend._colorForResult().
     * @returns void — hides the spinner tinted by the result as a side effect.
     */
    public void _LoadingBarResult(int color) {                        // hides the spinner tinted by a specific ACK result
        AVLoading_Handler.removeCallbacksAndMessages(null);            // cancel any pending auto-hide timeout
        if (AVLoading.isShown()) {                                      // only act if it's actually visible
            AVLoading.setIndicatorColor(color);                         // apply the result-specific tint
            AVLoading.smoothToHide();                                   // animate it away
        }
    }

    /**
     * Dismiss the boot-time "connecting..." spinner the first time any real
     * confirmation arrives (first packet parsed, over UDP or MQTT). Without
     * this it only ever self-clears via _LoadingBar()'s 10 s safety timeout,
     * even though the app is already live well before that. One-shot -
     * later calls are no-ops so it never fights the per-command spinner.
     *
     * @returns void — intentionally a no-op (see body comment).
     */
    public void _CancelTransportFallback() {                          // intentionally a no-op, kept for the existing DATAr call site
        // No-op: the transport supervisor is now persistent (it self-selects
        // local/cloud and reschedules), so a first confirmation must NOT cancel
        // it — that would disable later failover/recovery. Kept for the existing
        // DATAr call site. Supervision is torn down only in onPause()/onDestroy().
    }

    /**
     * Dismisses the boot-time "connecting..." spinner exactly once.
     *
     * @returns void — hides the loading bar the first time it's called as a side effect.
     */
    public void _ClearBootLoading() {                                 // dismisses the boot spinner exactly once
        if (bootLoadingCleared) return;                                 // already cleared
        bootLoadingCleared = true;                                      // mark as cleared, so later calls are no-ops
        _LoadingBar(false);                                             // hide the spinner
    }

    /* ====================================================== */
    /*  Shake button animation                                */
    /* ====================================================== */

    /**
     * Play a left-right shake animation on a button.
     * Used for tactile confirmation on button presses.
     *
     * @param button    View to animate. Must not be null.
     * @param duration  Animation duration in milliseconds.
     * @returns void — plays the shake animation as a side effect.
     */
    public void _ShakeButton(View button, int duration) {              // plays a left-right shake animation for tactile confirmation
        // Takes View rather than Button: the animation is pure translationX,
        // and the footer BG / TEST controls are held as TextView references.
        ObjectAnimator shake = ObjectAnimator.ofFloat(
                button, "translationX", 0f, 10f, -10f, 10f, -10f, 0f);  // left-right shake keyframes
        shake.setDuration(duration);                                    // apply the requested duration
        shake.start();                                                  // play it
    }

    /* ====================================================== */
    /*  ConnectInfo label effects - neon flicker / scanline    */
    /* ====================================================== */
    /*  Connected (Connected/Cloud) -> neon flicker (this label
     *  IS the good/normal state, so it stays in the theme's own
     *  accent colour - text_default - rather than switching to
     *  status_on_green, which would clash with the amber palette).
     *  Not connected (everything else) -> sliding red scanline
     *  underline, reusing status_off_red so it reads as "trouble"
     *  the same way every other status dot in the app already does.
     *  Both replace the old always-on rainbow gradient - see
     *  DataReceive._setStatus() for what calls these and when. */

    /**
     * Start the neon-flicker effect: an irregular alpha dip (like a
     * neon sign settling) plus a constant soft glow, looping forever.
     * Idempotent - returns immediately if already running.
     *
     * @param textView  The TextView to animate (typically TEXT_ConnectInfo).
     * @returns void — starts the neon-flicker animation as a side effect.
     */
    public void _NeonFlickerON(TextView textView) {                    // starts the neon-flicker effect on a label
        if (ConnectNeonAnimator != null && ConnectNeonAnimator.isRunning()) return; // already running - idempotent

        int glow = ContextCompat.getColor(this, R.color.text_glow_shadow); // glow shadow color
        textView.setShadowLayer(10f, 0f, 0f, glow);                    // apply the constant soft glow

        // Irregular flicker beats (three quick dips near the start of each
        // ~3.2s loop, then a long steady stretch) - keyframe fractions, not
        // a smooth sine, so it actually reads as "flicker" rather than "pulse".
        PropertyValuesHolder pvh = PropertyValuesHolder.ofKeyframe("alpha",
                Keyframe.ofFloat(0f,    1f),
                Keyframe.ofFloat(0.03f, 1f),
                Keyframe.ofFloat(0.04f, 0.4f),
                Keyframe.ofFloat(0.05f, 1f),
                Keyframe.ofFloat(0.06f, 1f),
                Keyframe.ofFloat(0.07f, 0.4f),
                Keyframe.ofFloat(0.08f, 1f),
                Keyframe.ofFloat(0.09f, 1f),
                Keyframe.ofFloat(0.10f, 0.4f),
                Keyframe.ofFloat(0.11f, 1f),
                Keyframe.ofFloat(1f,    1f));                          // irregular flicker keyframe sequence

        ConnectNeonAnimator = ObjectAnimator.ofPropertyValuesHolder(textView, pvh); // build the flicker animator
        ConnectNeonAnimator.setDuration(3200);                          // one full flicker loop's duration
        ConnectNeonAnimator.setRepeatCount(ValueAnimator.INFINITE);    // loop forever
        ConnectNeonAnimator.start();                                    // start it
    }

    /**
     * Stop the neon-flicker effect and restore the label to its normal,
     * fully-opaque, un-glowed state.
     *
     * @param textView  The TextView to reset (typically TEXT_ConnectInfo).
     * @returns void — stops the neon-flicker animation and resets the label as a side effect.
     */
    public void _NeonFlickerOFF(TextView textView) {                   // stops the neon-flicker effect and resets the label
        if (ConnectNeonAnimator != null && ConnectNeonAnimator.isRunning()) { // only cancel if actually running
            ConnectNeonAnimator.cancel();                               // stop the animator
        }
        textView.setAlpha(1f);                                          // restore full opacity
        textView.setShadowLayer(0f, 0f, 0f, 0);                        // remove the glow
    }

    /**
     * Start the scanline effect: a short bright bar slides back and forth
     * along the track just inside TEXT_ConnectInfo's bottom edge, sized to
     * whatever the current status text measures (the track's width already
     * follows _connectinfo via ConstraintLayout - see activity_main.xml).
     * Idempotent - returns immediately if already running.
     *
     * @returns void — starts the scanline animation as a side effect.
     */
    public void _ScanlineON() {                                        // starts the sliding scanline effect
        if (LAY_ConnectScanline == null || VIEW_ConnectScanlineFill == null) return; // views not bound yet
        if (ConnectScanlineAnimator != null && ConnectScanlineAnimator.isRunning()) return; // already running - idempotent

        LAY_ConnectScanline.setVisibility(View.VISIBLE);               // show the scanline track

        // Wait one layout pass so LAY_ConnectScanline has picked up
        // _connectinfo's just-changed width before we measure it.
        LAY_ConnectScanline.post(() -> {                                // defer until after the next layout pass
            int trackWidth = LAY_ConnectScanline.getWidth();            // measure the track's current width
            if (trackWidth <= 0) return;   // not laid out yet - next status change will retry

            int fillWidth = Math.max((int) (trackWidth * 0.4f), 1);    // fill bar is 40% of the track, at least 1px
            ViewGroup.LayoutParams lp = VIEW_ConnectScanlineFill.getLayoutParams(); // current fill-bar layout params
            lp.width = fillWidth;                                       // set the computed fill width
            VIEW_ConnectScanlineFill.setLayoutParams(lp);               // apply the updated params

            float range = trackWidth - fillWidth;                      // total distance the bar can slide
            ConnectScanlineAnimator = ValueAnimator.ofFloat(0f, range); // slide-distance animator
            ConnectScanlineAnimator.setDuration(1400);                  // one slide leg's duration
            ConnectScanlineAnimator.setRepeatCount(ValueAnimator.INFINITE); // loop forever
            ConnectScanlineAnimator.setRepeatMode(ValueAnimator.REVERSE); // ping-pong back and forth
            ConnectScanlineAnimator.setInterpolator(new AccelerateDecelerateInterpolator()); // smooth ease-in/ease-out
            ConnectScanlineAnimator.addUpdateListener(a ->
                    VIEW_ConnectScanlineFill.setTranslationX((float) a.getAnimatedValue())); // apply the slide offset each frame
            ConnectScanlineAnimator.start();                            // start the animation
        });
    }

    /**
     * Stop the scanline effect and hide the track entirely.
     *
     * @returns void — stops the scanline animation and hides the track as a side effect.
     */
    public void _ScanlineOFF() {                                       // stops the scanline effect and hides the track
        if (ConnectScanlineAnimator != null && ConnectScanlineAnimator.isRunning()) { // only cancel if actually running
            ConnectScanlineAnimator.cancel();                           // stop the animator
        }
        if (LAY_ConnectScanline != null) LAY_ConnectScanline.setVisibility(View.GONE); // hide the track
        if (VIEW_ConnectScanlineFill != null) VIEW_ConnectScanlineFill.setTranslationX(0f); // reset the fill bar's offset
    }

    /* ====================================================== */
    /*  Network helpers                                       */
    /* ====================================================== */

    /**
     * Check whether the device currently has an active WiFi connection.
     * Used by DATAr.isUdpAvailable() and the onResume() flow.
     *
     * @returns true if WiFi is connected.
     */
    @SuppressWarnings("deprecation") // NetworkInfo path is the only API available below minSdk 21's ceiling of API 23 (M) - no replacement exists pre-M
    public boolean _IsWifiConn() {                                     // checks whether the device currently has an active WiFi connection
        ConnectivityManager cm = (ConnectivityManager)
                getSystemService(Context.CONNECTIVITY_SERVICE);         // system connectivity service
        if (cm != null) {                                                // service is available
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {      // modern API path (M+)
                Network network = cm.getActiveNetwork();                 // the currently active network
                if (network != null) {                                   // a network is active
                    NetworkCapabilities capabilities = cm.getNetworkCapabilities(network); // its capabilities
                    return capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI); // true only if it's WiFi
                }
            } else {                                                     // legacy pre-M fallback path
                android.net.NetworkInfo ni = cm.getActiveNetworkInfo();  // legacy active-network info
                return ni != null && ni.getType() == ConnectivityManager.TYPE_WIFI && ni.isConnected(); // true only if it's connected WiFi
            }
        }
        return false;                                                   // no connectivity service or no active network
    }

    /**
     * Drive the top-left Arduino / WiFi-signal indicator from a 'w' link packet.
     *
     * The WiFi icon is a 5-level drawable (0 = down .. 4 = full); bars are
     * bucketed from |rssi| the same way the firmware does, so both ends agree.
     * The Arduino icon tints green when the board is reachable, grey/red when
     * the link is down. Marshalled onto the UI thread — 'w' can arrive off it.
     *
     * @param mag        |RSSI| in dBm (0 = link down).
     * @param wifiState  NET_WiFiStatus reported by the board (0 = OK, 1 = lost, 2 = retrying).
     * @returns void — updates the Arduino/WiFi status icons as a side effect.
     */
    public void updateWifiSignal(final int mag, final int wifiState) { // updates the Arduino/WiFi status icons from a link packet
        runOnUiThread(() -> {                                           // marshal onto the UI thread - 'w' can arrive off it
            if (IMG_WifiIcon == null || IMG_ArdIcon == null) return;    // icons not bound yet

            final boolean up = (mag != 0) && (wifiState == 0);         // up = there is a signal and the board reports state 0 (OK)

            int bars;                                  // match APP_RssiBars() on the board
            if (mag == 0)       bars = 0;                                // link down
            else if (mag <= 55) bars = 4;                                // strong signal
            else if (mag <= 65) bars = 3;                                // good signal
            else if (mag <= 75) bars = 2;                                // weak signal
            else                bars = 1;                                // very weak signal

            IMG_WifiIcon.setImageLevel(bars);          // level-list swaps the glyph
            int wifiTint = !up ? R.color.status_off_red
                    : (bars >= 3 ? R.color.status_on_green
                    : (bars == 2 ? R.color.status_ready_yellow
                                 : R.color.status_autooff_grey));        // tint by signal strength/link state
            IMG_WifiIcon.setColorFilter(ContextCompat.getColor(this, wifiTint)); // apply the WiFi icon tint

            IMG_ArdIcon.setColorFilter(ContextCompat.getColor(this,
                    up ? R.color.status_on_green : R.color.text_muted_grey)); // green if reachable, grey otherwise
        });
    }

    /**
     * Stores a new supply reading and shows it in the TERM tab's pill.
     *
     * @param mv     Supply voltage, mV.
     * @param ma     Supply current, mA.
     * @param status -1 = nothing from the board (dashes), 0 = board has no sensor data (zeros),
     *               1 = ok, 2 = over the sensor's range.
     * @returns void — updates the pill as a side effect.
     */
    public void updatePowerInfo(final int mv, final int ma, final int status) { // stores and shows a new supply reading
        runOnUiThread(() -> {                                           // frames can arrive off the UI thread
            powerMv = mv; powerMa = ma; powerStatus = status;           // remember it for theme changes
            refreshPowerInfo();                                          // show it
        });
    }

    /**
     * Repaints the supply pill from the last reading. Call on the UI thread.
     *
     * @returns void — updates the pill's text and color as a side effect.
     */
    public void refreshPowerInfo() {                                   // repaints the supply pill from the last reading
        if (TEXT_PowerInfo == null) return;                             // not bound yet
        if (powerStatus < 0) {                                           // link lost, or nothing received from the board yet
            TEXT_PowerInfo.setText("--.-- V  -.-- A");                  // dashes, same width as a real reading
            TEXT_PowerInfo.setTextColor(ContextCompat.getColor(this, R.color.text_muted_grey)); // grey like the idle icons
            return;                                                      // nothing else to show
        }
        boolean over = (powerStatus == 2);                              // real current is higher than shown
        TEXT_PowerInfo.setText(String.format(java.util.Locale.US, "%05.2f V %s%.2f A",
                powerMv / 1000f, over ? ">" : " ", powerMa / 1000f));    // volts and amps, 2 decimals
        TEXT_PowerInfo.setTextColor(over ? ContextCompat.getColor(this, R.color.status_off_red)
                : (powerStatus == 0) ? ContextCompat.getColor(this, R.color.text_muted_grey)
                : ThemeManager.getColor(this, R.color.text_default));    // red over range, grey zeros without a sensor, otherwise the theme's text color
    }

    /**
     * Forgets the last supply reading and shows dashes. Called when the link
     * to the board is lost, an old value must not look like a current one.
     *
     * @returns void — clears the pill as a side effect.
     */
    public void clearPowerInfo() {                                     // drops the supply reading when the link is lost
        updatePowerInfo(0, 0, -1);                                      // status -1 = dashes
    }

    /**
     * Asks the system to exempt this app from battery optimization, at most
     * once ever (guarded by its own "FuZz_Battery" prefs flag) - only after
     * a real widget-fetch failure has actually been shown, never on a bare
     * app launch, so the prompt has a concrete reason behind it instead of
     * appearing as unexplained nagging.
     *
     * NOT the root cause of the "connect() succeeds, subscribe() throws
     * reasonCode=32109" widget failure, ruled out live: battery
     * optimization was already off for this app and the failure still
     * reproduced identically, while MainActivity/MqttTransport's own
     * foreground MQTT connect (same broker/credentials/device) keeps
     * working fine. See WidgetStatusFetcher._mqttAttempt()'s doc for what
     * the real fix turned out to be (a QoS/keep-alive mismatch against that
     * working connect path). Left in place regardless - it's still correct
     * general-purpose reliability hygiene for background work on OEMs like
     * Samsung, just not what this specific bug needed. This can only ever
     * be a user-approved system dialog
     * (Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) - there is no
     * way to silently grant it from code, by Android design.
     *
     * @param failureDetail The widget failure's detail string, logged alongside the prompt for context.
     * @returns void — launches the system exemption-request dialog as a side effect, at most once ever.
     */
    private void _maybeRequestBatteryExemption(String failureDetail) { // asks (once) for battery-optimization exemption after a real failure
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE); // system power manager
        boolean alreadyExempt = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName()); // whether the standard Android check already says yes
        DiagLog.log(this, "BATTERY", "check: pm=" + (pm != null) + " alreadyExempt=" + alreadyExempt + " failureDetail=" + failureDetail); // durable trail of every check, not just the ones that end in a dialog
        if (pm == null || alreadyExempt) return;                        // can't check, or already exempted - nothing to do
        SharedPreferences prefs = getSharedPreferences("FuZz_Battery", MODE_PRIVATE); // small dedicated pref for the one-time guard
        if (prefs.getBoolean("asked", false)) {                          // already asked once this install
            DiagLog.log(this, "BATTERY", "already asked once this install - not asking again"); // durable trail: explains a "no popup" report without needing this exact moment's Logcat
            return;                                                       // never nag again
        }
        prefs.edit().putBoolean("asked", true).apply();                 // commit the guard before launching, so a crash mid-dialog can't loop this
        Log.i("BATTERY", "requesting battery-optimization exemption after widget failure: " + failureDetail); // log why this is firing
        try {
            Intent intent = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS); // system exemption-request dialog
            intent.setData(android.net.Uri.parse("package:" + getPackageName())); // target this app specifically
            startActivity(intent);                                       // show the system dialog - user must approve it
            DiagLog.log(this, "BATTERY", "startActivity(exemption intent) returned without throwing"); // durable trail: request was launched
        } catch (Exception e) {                                          // some OEMs/ROMs omit this dialog entirely
            Log.w("BATTERY", "could not launch battery-exemption request: " + e.getMessage()); // log and move on, non-fatal
            DiagLog.log(this, "BATTERY", "startActivity threw: " + e.getClass().getSimpleName() + ": " + e.getMessage()); // durable trail: exactly why no dialog appeared
        }
    }

    /**
     * Thin wrapper – delegates to DATAr.isUdpAvailable().
     * Kept here so subsystems can call Main._UDP_Available() without
     * needing a direct reference to DATAr.
     *
     * @returns true if the UDP socket is open and WiFi is connected.
     */
    public boolean _UDP_Available() {                                  // reports whether local UDP is currently usable
        return DATAr != null && DATAr.isUdpAvailable();                 // delegate to DataReceive's own check
    }

    /**
     * Reports whether the MQTT cloud session is live.
     *
     * @returns true while the MQTT cloud session is live.
     */
    public boolean _MqttConnected() {                                  // reports whether the MQTT cloud session is live
        return MQTT != null && MQTT.isConnected();                      // delegate to MqttTransport's own check
    }

    /**
     * A command can go out if EITHER transport is up: local UDP (WiFi) or
     * the MQTT cloud link. Used by DATAs to guard sends.
     *
     * @returns true if UDP or MQTT can carry a packet right now.
     */
    public boolean _TransportAvailable() {                             // reports whether any transport can carry a packet right now
        return _UDP_Available() || _MqttConnected();                    // true if either transport is live
    }

    /**
     * Publish one already-enveloped command frame over the cloud link.
     * Called by DATAs._transmit() when the local UDP path is unavailable.
     *
     * @param frame  Exact wire frame bytes.
     * @returns void — publishes the frame over MQTT as a side effect.
     */
    public void _MqttPublish(byte[] frame) {                           // publishes one wire frame over the MQTT cloud link
        if (MQTT != null) MQTT.publish(frame);                          // delegate to MqttTransport
    }

    /**
     * Decide + push the status label from the current WiFi/UDP/MQTT state.
     * Single source of truth for onResume() and _connectTransport(), so the
     * two never drift apart. (DATAr._confirmLive() covers the other case:
     * it's called from a receive path where liveness is already proven.)
     *
     * @returns void — pushes the correct status label as a side effect.
     */
    private void _refreshTransportStatus() {                          // decides + pushes the correct status label from live state
        if (DATAr == null) return;                                      // receiver not constructed yet
        // Cloud is only reported once the board has actually replied over
        // it (DATAr.isMqttArduinoAlive()) - a live MQTT SESSION alone
        // (_MqttConnected()) just means the phone reached the broker, not
        // that the Arduino is on the other end. Runs every SUPERVISE_MS, so
        // this also self-corrects Cloud -> CloudNoReply if the board goes
        // quiet over cloud without the session itself dropping.
        if (_UDP_Available())                 DATAr._setStatus(DataReceive.Status.Connected); // local UDP proven live
        else if (DATAr.isMqttArduinoAlive())    DATAr._setStatus(DataReceive.Status.Cloud); // board confirmed reachable over cloud
        else if (_MqttConnected())             DATAr._setStatus(DataReceive.Status.CloudNoReply); // broker session up, board silent
        else if (_IsWifiConn())                DATAr._setStatus(DataReceive.Status.NoConnection); // WiFi up but nothing else works
        else                                   DATAr._setStatus(DataReceive.Status.NoWifi); // no WiFi at all
    }

    /* ====================================================== */
    /*  Utility                                               */
    /* ====================================================== */

    /**
     * Convert a 6-character hex colour string to an int[3] {R, G, B}.
     *
     * @param hex  6-char hex string, e.g. "FF3C00"
     * @returns int[] { R, G, B } each 0-255
     */
    public int[] _HexToRgb(String hex) {                               // converts a 6-char hex color string to {R,G,B}
        return new int[]{
            Integer.parseInt(hex.substring(0, 2), 16),                  // red channel, first 2 hex chars
            Integer.parseInt(hex.substring(2, 4), 16),                  // green channel, next 2 hex chars
            Integer.parseInt(hex.substring(4, 6), 16)                   // blue channel, last 2 hex chars
        };
    }

} // End of MainActivity

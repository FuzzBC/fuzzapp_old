package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        StatusManager.java
 * Description: Alias: STS. Stores the current system status received from
 *              Arduino. Parses the binary TELEM_STATUS fields (via
 *              applyStatus). Drives all status-indicator ImageViews (TV,
 *              Motion, Ambilight, AmbientMode) with colour filters. Plays
 *              and stops the Ambilight rainbow animation on the LED
 *              buttons. Plays and stops the AmbientMode breathing
 *              animation. Animates temperature, humidity, and lux TextView
 *              updates. Provides simple boolean accessors for other
 *              classes to guard their logic (isAmbilightOn, isTvOn,
 *              isEnabled).
 *
 *              How to use:
 *                1. Instantiate in Main.onCreate():
 *                     STS = new StatusManager(this, LED, SET);
 *                2. Bind views (call after setContentView):
 *                     STS.init();
 *                3. Called by DATAr when status packets arrive:
 *                     STS.applyStatus(message)   - core status packet
 *                     STS.applyClimate(t, h)     - temperature + humidity
 *                     STS.applyEnable(on)        - LED enable
 *                     STS.applyLux(lux)          - lux level
 *                4. Boolean guards used by LED and SET:
 *                     STS.isAmbilightOn()
 *                     STS.isTvOn()
 *                     STS.isEnabled()
 *                     STS.getEnableDisable()
 *
 *              References used here (short aliases):
 *                Main = MainActivity, DATAs = DataSend, DATAr = DataReceive,
 *                LED = LEDManager, SET = SettingsManager, STS = StatusManager (this class)
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.animation.ValueAnimator;                               // drives ambilight/ambient/glow/temp/hum/lux animations
import android.animation.ArgbEvaluator;                               // color interpolation for the diffuser glow pulse
import android.animation.Animator;                                    // animation lifecycle callback type
import android.animation.AnimatorListenerAdapter;                     // convenience listener base for the glow animation
import android.graphics.Color;                                        // HSV color math for the ambilight comet
import android.text.Spannable;                                        // spannable text flags
import android.text.SpannableString;                                  // styled temp/hum/lux text
import android.text.style.ForegroundColorSpan;                        // colors the temp/hum unit suffix
import android.text.style.RelativeSizeSpan;                           // shrinks the temp/hum unit suffix
import android.text.style.StyleSpan;                                  // bolds the lux rating text
import android.graphics.Typeface;                                     // bold style constant for the lux rating
import android.view.View;                                             // generic view type (AmbientMode cell, refill fill bar)
import android.widget.ImageView;                                      // status indicator icons
import android.widget.TextView;                                       // temp/hum/lux/status text labels

import android.view.animation.LinearInterpolator;                     // constant-rate easing for looping animations
import android.graphics.drawable.GradientDrawable;                    // LED button background, recolored for the ambilight comet
import android.os.Build;                                              // SDK version check for VibrationEffect API selection
import android.os.VibrationEffect;                                    // modern vibration pattern API (API 26+)
import android.os.Vibrator;                                           // vibration service for the NO_WATER alert

import android.util.Log;                                              // diagnostic logging throughout state changes

import androidx.core.content.ContextCompat;                           // resolves color resources and system services

public class StatusManager {                                          // owns and renders all Arduino-reported system status

    private static final String TAG = "STATUS_MGR";                  // log tag for this class

    // --------------------------------------------------------
    // Status enums  (values must match Arduino hex encoding)
    // --------------------------------------------------------

    /** TV power state */
    public enum STS_Tv            { OFF, ON }                        // TV power state

    /** Motion sensor state */
    public enum STS_Motion        { AUTOOFF, OFF, READY, COM, BED }  // motion sensor state

    /** Ambilight (PC RGB capture) state */
    public enum STS_Ambilight     { OFF, ON }                        // Ambilight (PC RGB capture) state

    /** Ambient mode (automatic lighting) state */
    public enum STS_AmbientMode   { OFF, ON, READY }                 // ambient mode (automatic lighting) state

    /** LED strip hardware enable/disable state */
    public enum STS_EnableDisable { OFF, ON }                        // LED strip hardware enable/disable state

    /** Aromatherapy diffuser state */
    public enum STS_Diffuser     { OFF, ON, NO_WATER, NO_RESPONSE, PARFUM } // aromatherapy diffuser state

    // --------------------------------------------------------
    // Current state  (updated by applyStatus)
    // --------------------------------------------------------
    public STS_Tv            currentTv           = STS_Tv.OFF;       // current TV power state
    public STS_Motion        currentMotion       = STS_Motion.OFF;   // current motion sensor state
    public STS_Ambilight     currentAmbilight    = STS_Ambilight.OFF; // current Ambilight state
    public STS_AmbientMode   currentAmbientMode  = STS_AmbientMode.OFF; // current AmbientMode state

    /**
     * True once at least one status packet has been received.
     * Before that, the AmbientMode badge shows "N/A" rather than a
     * default OFF - OFF is a real state, "never connected" is not.
     */
    private boolean hasAmbientStatus = false;                        // whether any status packet has ever arrived yet

    public STS_EnableDisable currentEnableDisable = STS_EnableDisable.OFF; // current enable/disable state
    public STS_Diffuser      currentDiffuser      = STS_Diffuser.OFF; // current diffuser state

    /**
     * Parfum-mode remaining minutes, mirrored from the Arduino's 'pTTTT'
     * packet (0 = parfum inactive). Read by DiffuserUsagePopup's inline
     * PARFUM MODE accordion so it opens pre-filled/expanded showing the
     * live countdown when parfum is already running.
     */
    public int parfumRemainingMin = 0;                               // live Parfum-mode remaining minutes, 0 = inactive

    /**
     * Whether the diffuser's force-shutdown lock ("shut down for this
     * session") is currently engaged, mirrored from TELEM_DIFFUSER_STATUS's
     * forced_shutdown field. Read by DiffuserUsagePopup to show the locked
     * banner and reflect the button's own state.
     */
    public boolean diffuserForceShutdownActive = false;              // live force-shutdown lock state, false = unlocked

    public int currentTemp = 0;                                      // last received temperature in degrees C (0-255 hex)
    public int currentHum  = 0;                                      // last received humidity in % (0-255 hex)
    public int currentLux        = 0;                                 // last received lux value

    /**
     * Last computed diffuser refill-remaining percent (0-100), or -1 when
     * there's no refill history yet to estimate from ('u' packet with
     * refillCount == 0 or avgMin == 0 - see applyDiffuserUsage()).
     */
    public int diffuserRefillPercent = -1;                           // last computed diffuser refill-remaining percent, -1 = no estimate yet

    /**
     * Raw fields behind diffuserRefillPercent, from the last 'u' packet -
     * kept around so a long-press on the badge (see STS_Box_DiffuserRefill,
     * DiffuserUsagePopup) can show a proper remaining-time estimate on
     * demand, not just the rounded percent already on screen.
     */
    public int diffuserUsageAccumMin     = 0;                        // effective minutes run since the last refill
    public int diffuserUsageAvgMin       = 0;                        // rolling average of completed refill cycles, minutes
    public int diffuserUsageRefillCount  = 0;                        // valid entries in the rolling history, 0-10
    public int diffuserUsageTotalRefills = 0;                        // lifetime refill count

    /**
     * Full refill-cycle history in minutes, oldest first - only populated on
     * demand (see DataSend.sendDiffuserHistory()/applyDiffuserHistory()), not
     * part of the periodic status push. Entries beyond diffuserHistoryCount
     * are stale/unused.
     */
    public int[] diffuserHistoryMin   = new int[10];                // full refill-cycle history in minutes, oldest first
    public int   diffuserHistoryCount = 0;                          // valid entries in diffuserHistoryMin, 0-10

    // --------------------------------------------------------
    // Views
    // --------------------------------------------------------
    public TextView STS_Text_Temp;                                  // temperature display label
    public TextView STS_Text_Hum;                                   // humidity display label
    public TextView STS_Text_Lux;                                   // lux + average display label
    public ImageView STS_IMG_Tv;                                    // TV status indicator icon
    public ImageView STS_IMG_Motion;                                // motion sensor status indicator icon
    public ImageView STS_IMG_Ambilight;                             // Ambilight status indicator icon

    /** Diffuser status indicator icon (OFF=yellow, ON=green, NO_WATER=light blue, NO_RESPONSE=red) */
    public ImageView STS_IMG_Diffuser;                              // diffuser status indicator icon

    public ImageView STS_IMG_DiffuserRefillIcon;                    // top-left diffuser refill badge icon, tint mirrors refill-remaining level
    public TextView STS_Text_DiffuserRefillPercent;                 // top-left diffuser refill badge percent label
    public View STS_View_DiffuserRefillFill;                        // top-left diffuser refill badge bottom fill bar
    public View STS_Box_DiffuserRefill;                             // top-left diffuser refill badge, the whole tappable cell

    /**
     * AmbientMode indicator icon.
     * Click  = enable ambient mode.
     * Long-click = disable ambient mode.
     */
    public ImageView STS_IMG_AmbientMode;                           // AmbientMode indicator icon
    public View STS_Cell_AmbientMode;                               // the whole AMB cell (bulb + status + label), the tap target

    /**
     * AmbientMode value label in the badge grid.
     * Reads "N/A" until the first status packet arrives, then
     * ON / READY / OFF - see _updateAmbientStatusText().
     */
    public TextView STS_Text_AmbientStatus;                         // AmbientMode value label in the badge grid

    // --------------------------------------------------------
    // Animators
    // --------------------------------------------------------
    private ValueAnimator ambientModeAnimator;                      // animates the AmbientMode icon breathing pulse
    private ValueAnimator ambilightAnimator;                        // animates the Ambilight rainbow on LED buttons
    private ValueAnimator diffuserGlowAnimator;                     // short glow pulse on the diffuser icon accompanying the NO_WATER buzz

    // --------------------------------------------------------
    // References
    // --------------------------------------------------------
    /**
     * Main - used for:
     *   Main._Toast()        short user messages
     *   Main._Console()      debug console
     *   Main.runOnUiThread() (not needed here - called on UI thread)
     *   Main.getResources()  colour lookups
     */
    private final MainActivity Main;                                 // back-reference to the hosting activity

    /**
     * LED - used to:
     *   LED.deselectAll()     when ambilight turns on/off
     *   LED.lockSaveDual()    when AmbientMode or Ambilight is ON
     *   LED.unlockSaveDual()  when both are OFF
     *   LED.LED_BTN_Leds[]    for the Ambilight rainbow animation
     *   LED.LED_Color[][]     to restore colours after ambilight off
     *   LED.LED_AMBILIGHT     how many LEDs to animate
     * Alias: LED (LEDManager)
     * Note: injected late via setDependencies() from Main.onCreate()
     */
    private LEDManager LED;                                          // late-injected LED manager reference

    /**
     * SET - used to:
     *   SET.updateEnableDisableButton()  sync the Enable/Disable button label
     * Alias: SET (SettingsManager)
     * Note: injected late via setDependencies() from Main.onCreate()
     */
    private SettingsManager SET;                                     // late-injected settings manager reference

    /**
     * DATAs - used to:
     *   DATAs.sendAmbientMode(true/false)  when user taps the icon
     * Alias: DATAs (DataSend)
     */
    private final DataSend DATAs;                                    // command sender for AmbientMode toggles

    // --------------------------------------------------------
    // Constructor
    // --------------------------------------------------------
    /**
     * Creates the status manager bound to its collaborators.
     *
     * @param main Running MainActivity (alias: Main).
     * @param led  LEDManager instance (alias: LED).
     * @param set  SettingsManager instance (alias: SET).
     * @param udps DataSend instance (alias: DATAs).
     */
    public StatusManager(MainActivity main, LEDManager led,
                         SettingsManager set, DataSend udps) {       // stores all collaborator references
        this.Main = main;                                             // save activity back-reference
        this.LED  = led;                                              // save LED manager reference
        this.SET  = set;                                              // save settings manager reference
        this.DATAs = udps;                                            // save command sender reference
    }

    /**
     * Late-injects LED and SET after they have been constructed.
     * Called from Main.onCreate() after all classes are instantiated,
     * because STS is constructed before LED/SET to break the
     * circular dependency chain.
     *
     * @param led LEDManager instance (alias: LED).
     * @param set SettingsManager instance (alias: SET).
     * @returns void — updates the late-injected references.
     */
    public void setDependencies(LEDManager led, SettingsManager set) { // late-injects LED/SET references
        this.LED = led;                                               // set LED manager reference
        this.SET = set;                                               // set settings manager reference
    }

    // ========================================================
    //  Initialisation  (call from Main.onCreate)
    // ========================================================

    /**
     * Binds all STS-related views and attaches listeners. Must be called
     * after setContentView() in Main.
     *
     * @returns void — binds views and wires listeners as a side effect.
     */
    public void init() {                                             // binds views, attaches click listeners
        // Bind views
        STS_Text_Temp      = Main.findViewById(R.id._temperature);    // bind temperature label
        STS_Text_Hum       = Main.findViewById(R.id._humidity);       // bind humidity label
        STS_Text_Lux       = Main.findViewById(R.id._lux);            // bind lux label
        STS_IMG_Tv         = Main.findViewById(R.id.sts_tv);          // bind TV status icon
        STS_IMG_Motion     = Main.findViewById(R.id.sts_motion);      // bind motion status icon
        STS_IMG_Ambilight  = Main.findViewById(R.id.sts_ambilight);   // bind Ambilight status icon
        STS_IMG_AmbientMode = Main.findViewById(R.id._ambientmode);   // bind AmbientMode icon
        STS_Cell_AmbientMode = Main.findViewById(R.id._ll_ambientmode); // bind AmbientMode tap-target cell
        STS_Text_AmbientStatus = Main.findViewById(R.id._ambientmode_status); // bind AmbientMode status text
        STS_IMG_Diffuser   = Main.findViewById(R.id.sts_diffuser);    // bind diffuser status icon
        STS_IMG_DiffuserRefillIcon     = Main.findViewById(R.id._diffuser_refill_icon); // bind refill badge icon
        STS_Text_DiffuserRefillPercent = Main.findViewById(R.id._diffuser_refill_percent); // bind refill badge percent text
        STS_View_DiffuserRefillFill    = Main.findViewById(R.id._diffuser_refill_fill); // bind refill badge fill bar
        STS_Box_DiffuserRefill         = Main.findViewById(R.id._diffuser_refill_box); // bind refill badge tap target

        applyThemeColors();                                            // apply initial theme-aware colors

        // Click: enable AmbientMode (only valid from READY status)
        STS_Cell_AmbientMode.setOnClickListener(v -> {                 // tap enables AmbientMode
            if (currentAmbientMode != STS_AmbientMode.READY) return;   // only valid from READY
            DATAs.sendAmbientMode(true);                                // send enable command
            LED._deselectAll();                                        // clear any LED selection
            Main._Toast("{ AMBIENT MODE ON }");                        // confirm via toast
            Main._Console(false, "►►", "AMBIENT MODE {#G}ON{##}");    // log to console
        });

        // Long-click: disable AmbientMode (only if currently ON)
        STS_Cell_AmbientMode.setOnLongClickListener(v -> {              // hold disables AmbientMode
            if (currentAmbientMode == STS_AmbientMode.ON) {             // only valid while ON
                DATAs.sendAmbientMode(false);                            // send disable command
                Main._Toast("{ AMBIENT MODE OFF }");                     // confirm via toast
                Main._Console(false, "►►", "AMBIENT MODE {#R}OFF{##}"); // log to console
            } else {
                Main._Toast("{ AMBIENT MODE NOT ON }");                  // nothing to disable
            }
            return true;                                                 // consume the long-click
        });

        // OFF has no valid action (enable needs READY) - disable the view
        STS_Cell_AmbientMode.setEnabled(currentAmbientMode != STS_AmbientMode.OFF); // disable cell entirely while OFF

        // Long-press on the diffuser refill badge: show a remaining-time estimate,
        // with an inline PARFUM MODE accordion of its own now (see
        // DiffuserUsagePopup's class doc) - the diffuser icon itself no
        // longer opens Parfum directly on long-press, that entry point
        // moved into this popup to keep one obvious place for every
        // diffuser action instead of two different long-press targets.
        // Live parfum minutes requested up front (board replies 'p' only
        // while a window is active) so the accordion opens pre-filled if
        // one's already running.
        STS_Box_DiffuserRefill.setOnLongClickListener(v -> {            // hold opens the diffuser usage/Parfum popup
            if (DATAs != null) DATAs.sendDiffuserStatus();               // request fresh status so the popup shows live numbers
            new DiffuserUsagePopup(Main).show(v, diffuserRefillPercent,
                    diffuserUsageAccumMin, diffuserUsageAvgMin,
                    diffuserUsageRefillCount, diffuserUsageTotalRefills,
                    currentDiffuser == STS_Diffuser.PARFUM, parfumRemainingMin,
                    currentDiffuser == STS_Diffuser.NO_WATER,
                    diffuserForceShutdownActive);                        // build and show the popup with current state
            return true;                                                 // consume the long-click
        });
    }

    /**
     * Re-tints the top status row's accent text (temp/hum/lux values) to
     * the active theme. Called once from init(), and again from
     * SettingsManager.applyTheme() after a live theme switch.
     *
     * @returns void — retints views as a side effect.
     */
    public void applyThemeColors() {                                // retints top status row for active theme
        int textColor = ThemeManager.getColor(Main, R.color.text_default); // theme-resolved default text color
        if (STS_Text_Temp != null) STS_Text_Temp.setTextColor(textColor); // retint temperature label
        if (STS_Text_Hum  != null) STS_Text_Hum.setTextColor(textColor); // retint humidity label
        if (STS_Text_Lux  != null) STS_Text_Lux.setTextColor(textColor); // retint lux label

        // Panel border (XML background _temp_hum) - was never re-tinted,
        // so it stayed AMBER-coloured under every other theme.
        ThemeManager.tintFrameStroke(Main,
                Main.findViewById(R.id._temp_hum_ambient), R.color.stroke_line_color); // retint temp/hum/ambient panel border
        ThemeManager.tintFrameStroke(Main,
                Main.findViewById(R.id._ard_wifi_box), R.color.stroke_line_color); // retint Arduino/WiFi box border
        ThemeManager.tintFrameStroke(Main,
                Main.findViewById(R.id._power_info), R.color.stroke_line_color); // retint supply voltage/current pill border
        Main.refreshPowerInfo();                                       // repaint its text in the theme's color
        ThemeManager.tintFrameStroke(Main,
                Main.findViewById(R.id._diffuser_refill_box), R.color.stroke_line_color); // retint diffuser refill box border

        // AmbientMode: ON self-corrects next animation frame; READY is static, so refresh it now.
        if (STS_IMG_AmbientMode != null && currentAmbientMode == STS_AmbientMode.READY) { // static READY icon needs an explicit refresh
            STS_IMG_AmbientMode.setColorFilter(textColor);               // apply theme text color
        }
    }

    // ========================================================
    //  Status packet parser  (called by DATAr)
    // ========================================================

    /**
     * Parses a full status packet and updates all STS state + UI.
     *
     * Temperature/humidity and Enable/Disable used to ride along in this
     * same packet (older 17-char ASCII format) but now arrive in their own
     * packets - climate in TELEM_CLIMATE, enable in TELEM_ENABLE - so this
     * parser only ever reads the 5 fields below; see
     * DataReceive._recvClimate() / the enable handler for those.
     *
     * Called by DATAr on the UI thread.
     *
     * PROTOCOL ADAPTATION: was applyStatus(String message), parsing 5 hex
     * pairs out of an ASCII "sAAbbCCddHH" packet. TELEM_STATUS's binary
     * fields (tv, motion, udpraw, ambient, diffuser_summary) are the exact
     * same 5 values in the exact same order, so this now takes them
     * directly - see DataReceive's TELEM_STATUS case.
     *
     * @param tv       STS_Tv ordinal.
     * @param motion   STS_Motion ordinal.
     * @param udpraw   STS_Ambilight ordinal.
     * @param ambient  STS_AmbientMode ordinal.
     * @param diffuser STS_Diffuser ordinal (4 = PARFUM).
     * @returns void — updates all status state and UI as a side effect.
     */
    public void applyStatus(int tv, int motion, int udpraw, int ambient, int diffuser) { // parses/applies core status packet fields
        Log.v(TAG, "applyStatus(tv=" + tv + " motion=" + motion + " udpraw=" + udpraw + " ambient=" + ambient + " diffuser=" + diffuser + ")"); // verbose log of raw input
        // Decode each field into locals first, so we can detect a true no-op
        // update before touching any state or UI (avoids spamming icon
        // recolors / lock toggles / animations on every identical packet —
        // e.g. the Arduino-side periodic diffuser status ping).
        // Climate (TELEM_CLIMATE) and enable (TELEM_ENABLE) arrive in their
        // own frames now.
        STS_Tv            newTv          = STS_Tv.values()[tv];         // decode TV ordinal
        STS_Motion        newMotion      = STS_Motion.values()[motion]; // decode motion ordinal
        STS_Ambilight     newAmbilight   = STS_Ambilight.values()[udpraw]; // decode ambilight ordinal
        STS_AmbientMode   newAmbientMode = STS_AmbientMode.values()[ambient]; // decode ambient mode ordinal
        STS_Diffuser      newDiffuser    = STS_Diffuser.values()[diffuser]; // decode diffuser ordinal

        // Piggyback onto the widget's own cache - see WidgetScheduling.pushLiveUpdate()'s
        // doc. Placed before the unchanged-bailout below so a fresh status
        // packet still counts as "the link is alive right now" for the
        // widget even when the decoded fields happen to match last time.
        WidgetScheduling.pushLiveUpdate(Main, null, null, null,
                newDiffuser == STS_Diffuser.NO_WATER, Main._UDP_Available() ? "WIFI" : "CLOUD"); // refresh widget cache with liveness + OOW flag

        // First packet ever: reveal the real AmbientMode state even if it
        // happens to equal the OFF default (which would otherwise be
        // swallowed by the no-op bail-out right below).
        if (!hasAmbientStatus) {                                         // very first status packet ever received
            hasAmbientStatus = true;                                     // mark that real status data has arrived
            _updateAmbientStatusText(newAmbientMode);                    // reveal the real AmbientMode text immediately
        }

        // ── Bail out if every value is identical to last time ────
        if (newTv == currentTv
                && newMotion == currentMotion
                && newAmbilight == currentAmbilight
                && newAmbientMode == currentAmbientMode
                && newDiffuser == currentDiffuser) {                    // every field unchanged from last time
            return;                                                      // nothing to update
        }
        Log.d(TAG, "state changed: tv=" + newTv + " motion=" + newMotion + " ambilight=" + newAmbilight
                + " ambientMode=" + newAmbientMode + " diffuser=" + newDiffuser); // log the detected change

        // Verbose diffuser-specific log - only fires when the diffuser field
        // itself actually changed (not just piggybacking on some other field
        // in this packet), so it's a clean signal for "did the SmartTV<->
        // diffuser link's reachability just change" without noise from
        // TV/motion/ambilight flipping on their own.
        if (newDiffuser != currentDiffuser) {                           // diffuser field itself changed
            Main._Console(false, "◄◄", "DIFFUSER STATUS [{#C}" + currentDiffuser
                    + "{##}] -> [{#C}" + newDiffuser + "{##}]");        // log the diffuser transition
        }

        // Commit the decoded values (currentTemp/currentHum are committed
        // further below, right where their animated-update check already
        // lived, so that sub-logic is untouched)
        currentTv          = newTv;                                     // commit TV state
        currentMotion      = newMotion;                                 // commit motion state
        currentAmbilight   = newAmbilight;                               // commit ambilight state
        currentAmbientMode = newAmbientMode;                             // commit ambient mode state
        currentDiffuser    = newDiffuser;                                // commit diffuser state

        // Let LED (re)start/stop the local HB effect replay on TV on/off edges -
        // the wire protocol never says "an HB effect is animating", only TV state.
        if (LED != null) LED.notifyTvOnChanged(currentTv == STS_Tv.ON); // forward TV edge to HB effect simulator

        // Ambilight/UDPRAW owns HB (mirrors COM/BED/LAMP) and the TV LED rainbow
        // while capturing - firmware disables the HB effect entirely during this.
        if (LED != null) LED.notifyAmbilightChanged(currentAmbilight == STS_Ambilight.ON); // forward ambilight edge

        // Let LED show a locally-generated random HB pattern while motion is
        // triggered (COM/BED) with RANDOM COLOR on - the wire protocol can't
        // carry the firmware's real per-pixel random draws back (see HBFx).
        if (LED != null) LED.notifyMotionChanged(currentMotion == STS_Motion.COM
                || currentMotion == STS_Motion.BED);                     // forward motion-triggered edge

        // ── TV icon ──────────────────────────────────────────
        // Green = ON, Red = OFF
        STS_IMG_Tv.setColorFilter(currentTv == STS_Tv.ON
                ? ContextCompat.getColor(Main, R.color.status_on_green)
                : ContextCompat.getColor(Main, R.color.status_off_red)); // recolor TV icon by state

        // ── Motion icon ──────────────────────────────────────
        // AUTOOFF = grey, READY = yellow, COM/BED = green, OFF = red
        if      (currentMotion == STS_Motion.AUTOOFF)                    // motion auto-disarmed
            STS_IMG_Motion.setColorFilter(ContextCompat.getColor(Main, R.color.status_autooff_grey)); // grey icon
        else if (currentMotion == STS_Motion.READY)                      // armed, awaiting trigger
            STS_IMG_Motion.setColorFilter(ContextCompat.getColor(Main, R.color.status_ready_yellow)); // yellow icon
        else if (currentMotion == STS_Motion.COM
                || currentMotion == STS_Motion.BED)                      // currently triggered
            STS_IMG_Motion.setColorFilter(ContextCompat.getColor(Main, R.color.status_on_green)); // green icon
        else                                                              // OFF
            STS_IMG_Motion.setColorFilter(ContextCompat.getColor(Main, R.color.status_off_red)); // red icon

        // ── Ambilight icon & LED rainbow ─────────────────────
        if (currentAmbilight == STS_Ambilight.ON) {                     // Ambilight capture active
            // TV icon turns cyan while Ambilight is active
            STS_IMG_Tv.setColorFilter(ContextCompat.getColor(Main, R.color.status_special_cyan)); // TV icon shows special cyan
            STS_IMG_Ambilight.setColorFilter(ContextCompat.getColor(Main, R.color.status_on_green)); // ambilight icon green
            _startAmbilightEffect();                                     // start the rainbow comet animation
        } else {                                                          // Ambilight not active
            STS_IMG_Ambilight.setColorFilter(ContextCompat.getColor(Main, R.color.status_off_red)); // ambilight icon red
            _stopAmbilightEffect();                                       // stop the rainbow comet animation
        }

        // ── AmbientMode icon & breathing animation ────────────
        // The badge cell itself is always visible now (it's a peer of
        // Temp/Hum/Lux in the grid); only the icon tint and status text
        // change between states, so an OFF reading never leaves a blank
        // cell in the grid.
        if (currentAmbientMode == STS_AmbientMode.ON) {                 // ambient mode active
            _startAmbientModeEffect();                                   // start the breathing pulse
        } else if (currentAmbientMode == STS_AmbientMode.READY) {       // ready, but not yet on
            _stopAmbientModeEffect();                                    // stop any breathing pulse
            STS_IMG_AmbientMode.setColorFilter(
                    ThemeManager.getColor(Main, R.color.text_default));  // static themed icon color
        } else {
            // OFF - stop breathing, dim the icon rather than hide it
            _stopAmbientModeEffect();                                    // stop any breathing pulse
            STS_IMG_AmbientMode.setColorFilter(
                    ContextCompat.getColor(Main, R.color.text_muted_grey)); // dimmed icon color
        }
        // Enable = READY (can turn ON) or ON (can turn OFF); OFF has no valid action
        STS_Cell_AmbientMode.setEnabled(currentAmbientMode != STS_AmbientMode.OFF); // enable tap target unless OFF
        _updateAmbientStatusText(currentAmbientMode);                    // refresh the AmbientMode value label

        // ── Diffuser icon ────────────────────────────────────
        // OFF = yellow, ON = green, NO_WATER = light blue,
        // NO_RESPONSE = red, PARFUM = violet
        switch (currentDiffuser) {                                       // pick icon tint (and side effects) by diffuser state
            case ON:
                STS_IMG_Diffuser.setColorFilter(ContextCompat.getColor(Main, R.color.status_on_green)); // green icon
                break;
            case PARFUM:
                STS_IMG_Diffuser.setColorFilter(ContextCompat.getColor(Main, R.color.status_parfum_violet)); // violet icon
                break;
            case NO_WATER:
                STS_IMG_Diffuser.setColorFilter(ContextCompat.getColor(Main, R.color.status_no_water_blue)); // light blue icon
                _vibrateNoWater();                                         // haptic alert on OOW transition
                _glowDiffuserIcon();                                       // visual glow companion to the haptic
                break;
            case NO_RESPONSE:
                STS_IMG_Diffuser.setColorFilter(ContextCompat.getColor(Main, R.color.status_off_red)); // red icon
                break;
            case OFF:
            default:
                STS_IMG_Diffuser.setColorFilter(ContextCompat.getColor(Main, R.color.status_ready_yellow)); // yellow icon
                break;
        }

        // ── SaveDual button lock / unlock ────────────────────
        // Locked when AmbientMode or Ambilight is active
        if (currentAmbientMode == STS_AmbientMode.ON
                || currentAmbilight == STS_Ambilight.ON) {              // either exclusive mode active
            LED.lockSaveDual();                                          // lock the SaveDual button
        } else {
            LED.unlockSaveDual();                                        // unlock the SaveDual button
        }
    }

    // ========================================================
    //  Climate + enable  (split out of the core status packet)
    // ========================================================

    /**
     * Applies an animated temperature+humidity update. Each value animates
     * independently and only when it actually changed.
     *
     * @param rawTemp Temperature in degrees C.
     * @param rawHum  Relative humidity in %.
     * @returns void — animates and commits the changed values.
     */
    public void applyClimate(int rawTemp, int rawHum) {              // applies animated temperature+humidity update
        Log.v(TAG, "applyClimate(temp=" + rawTemp + " hum=" + rawHum + ")"); // verbose log of raw input
        // Piggyback onto the widget's own cache - see WidgetScheduling.pushLiveUpdate()'s
        // doc for why this matters (the widget was previously 100% dependent
        // on its own separate, flakier background fetch).
        WidgetScheduling.pushLiveUpdate(Main, rawTemp, rawHum, null, null, Main._UDP_Available() ? "WIFI" : "CLOUD"); // refresh widget cache
        if (rawTemp != currentTemp) {                                    // temperature actually changed
            _animateTempHum(STS_Text_Temp, currentTemp, rawTemp, " °c",
                    ContextCompat.getColor(Main, R.color.icon_tint_temperature)); // animate the temperature label
            currentTemp = rawTemp;                                        // commit the new value
        }
        if (rawHum != currentHum) {                                      // humidity actually changed
            _animateTempHum(STS_Text_Hum, currentHum, rawHum, " %",
                    ContextCompat.getColor(Main, R.color.icon_tint_humidity)); // animate the humidity label
            currentHum = rawHum;                                          // commit the new value
        }
    }

    /**
     * Applies the global LED enable/disable state. No-op when unchanged.
     *
     * @param on True = LEDs enabled.
     * @returns void — updates state and the Enable/Disable button as a side effect.
     */
    public void applyEnable(boolean on) {                            // applies LED strip enable/disable state
        STS_EnableDisable next = on ? STS_EnableDisable.ON : STS_EnableDisable.OFF; // decode the new state
        if (next == currentEnableDisable) return;                       // no-op if unchanged
        Log.d(TAG, "applyEnable: " + currentEnableDisable + " -> " + next); // log the transition
        currentEnableDisable = next;                                     // commit the new state
        SET.updateEnableDisableButton(on);                               // sync the settings button label
    }

    // ========================================================
    //  Lux update  (called by DATAr)
    // ========================================================

    /**
     * Animates the lux-level display.
     *
     * @param lux New classified lux level (1..5).
     * @returns void — animates and commits the new lux value.
     */
    public void applyLux(int lux) {                                  // animates lux level display
        Log.v(TAG, "applyLux(" + currentLux + " -> " + lux + ")");      // verbose log of the transition
        _animateLux(currentLux, lux);                                    // animate the lux rating text
        currentLux = lux;                                                 // commit the new value
    }

    // ========================================================
    //  Ambilight rainbow animation
    // ========================================================

    private static final int COMET_LENGTH = 8;                       // how many LEDs are lit in the comet's fading tail
    private static final long COMET_LAP_MS = 2500;                   // time for the comet head to complete one full lap

    /**
     * Starts the rainbow "comet" animation on the first LED_AMBILIGHT
     * buttons: a bright, hue-cycling head sweeps around the ring with a
     * fading tail behind it, the rest of the ring left dark. If already
     * running, returns immediately.
     *
     * @returns void — starts the animator as a side effect.
     */
    private void _startAmbilightEffect() {                          // starts rainbow comet animation on LED buttons
        if (ambilightAnimator != null && ambilightAnimator.isRunning()) return; // already running, no-op

        ambilightAnimator = ValueAnimator.ofFloat(0, 1);                // drives the comet head position, 0-1 fraction around the ring
        ambilightAnimator.setDuration(COMET_LAP_MS);                    // one full lap duration
        ambilightAnimator.setRepeatCount(ValueAnimator.INFINITE);       // loop forever
        ambilightAnimator.setInterpolator(new LinearInterpolator());   // constant-speed sweep

        int n = LED.LED_AMBILIGHT;                                       // number of LEDs to animate
        float tailFrac = COMET_LENGTH / (float) n;                      // fraction of the ring covered by the fading tail

        ambilightAnimator.addUpdateListener(anim -> {                    // on each animation frame
            float headPos = (float) anim.getAnimatedValue(); // 0..1 fraction around the ring
            float hue = headPos * 360f; // colour cycles once per lap

            for (int i = 0; i < n; i++) {                                 // walk every LED in the ring
                float ledPos = i / (float) n;                             // this LED's fractional position
                float diff = headPos - ledPos;                            // distance from head, may be negative
                diff -= Math.floor(diff); // wrap into [0,1), distance behind the head

                int color;                                                 // this LED's computed color for this frame
                if (diff < tailFrac) {                                    // within the fading tail
                    float brightness = 1f - (diff / tailFrac); // 1 at head, fading to 0 at tail end
                    color = Color.HSVToColor(new float[]{hue, 1f, brightness}); // hue-cycled, brightness-faded color
                } else {
                    color = Color.BLACK; // dark background behind the tail
                }

                // GradientDrawable ignores setColor() once setColors() has ever run on
                // it (which updateColor()/_setColorNow() do for every LED button, e.g.
                // the random startup paint) - the old gradient stop array keeps
                // rendering. Use setColors() here too, matching that convention,
                // otherwise the ring visibly never leaves its startup colour.
                GradientDrawable dr = (GradientDrawable)
                        LED.LED_BTN_Leds[i].getBackground().mutate();    // mutate this LED button's background drawable
                dr.setGradientType(GradientDrawable.LINEAR_GRADIENT);    // ensure a gradient-type drawable
                dr.setOrientation(GradientDrawable.Orientation.LEFT_RIGHT); // orientation doesn't matter for a flat color
                dr.setColors(new int[]{color, color});                   // flat single color via the gradient stops
            }
        });

        ambilightAnimator.start();                                       // begin the comet animation
        LED._deselectAll(); // Cannot select while Ambilight is active
    }

    /**
     * Stops the Ambilight rainbow animation and restores each button to
     * the last known LED colour.
     *
     * @returns void — cancels the animator and restores colors as a side effect.
     */
    private void _stopAmbilightEffect() {                           // stops rainbow animation, restores stored colors
        if (ambilightAnimator == null || !ambilightAnimator.isRunning()) return; // not running, nothing to stop

        ambilightAnimator.cancel();                                      // stop the comet animation

        // Restore stored colours
        for (int i = 0; i < LED.LED_AMBILIGHT; i++) {                    // walk every animated LED
            GradientDrawable dr = (GradientDrawable)
                    LED.LED_BTN_Leds[i].getBackground().mutate();        // mutate this LED button's background drawable
            int color = Color.argb(255,
                    LED.LED_Color[i][LED._R],
                    LED.LED_Color[i][LED._G],
                    LED.LED_Color[i][LED._B]);                           // reconstruct the last known stored color
            dr.setGradientType(GradientDrawable.LINEAR_GRADIENT);        // ensure a gradient-type drawable
            dr.setOrientation(GradientDrawable.Orientation.LEFT_RIGHT);  // orientation doesn't matter for a flat color
            dr.setColors(new int[]{color, color});                       // restore the flat stored color
        }
        LED._deselectAll();                                               // clear selection state after restoring colors
    }

    // ========================================================
    //  AmbientMode breathing animation
    // ========================================================

    /**
     * Starts the slow alpha-pulse ("breathing") animation on the
     * AmbientMode icon. If already running, returns immediately.
     *
     * @returns void — starts the animator as a side effect.
     */
    private void _startAmbientModeEffect() {                        // starts breathing pulse animation on AmbientMode icon
        if (ambientModeAnimator != null && ambientModeAnimator.isRunning()) return; // already running, no-op

        ambientModeAnimator = ValueAnimator.ofFloat(0, 1);              // drives the breathing phase, 0-1
        ambientModeAnimator.setDuration(3000); // 3 s per breath
        ambientModeAnimator.setRepeatCount(ValueAnimator.INFINITE);     // loop forever
        ambientModeAnimator.setInterpolator(new LinearInterpolator());  // constant-rate phase advance

        ambientModeAnimator.addUpdateListener(anim -> {                  // on each animation frame
            // Resolved fresh every frame so a live theme switch is reflected immediately.
            int defaultColor = ThemeManager.getColor(Main, R.color.text_default); // re-resolve theme color every frame
            float val   = (float) anim.getAnimatedValue();               // current breathing phase, 0-1
            // Sinusoidal alpha between 128 and 255
            int   alpha = (int) (255 * (0.5f + 0.5f * Math.sin(val * Math.PI))); // sinusoidal alpha for a smooth breath
            int   color = (defaultColor & 0x00FFFFFF) | (alpha << 24);   // apply the computed alpha to the theme color
            STS_IMG_AmbientMode.setColorFilter(color);                   // apply the pulsing color filter
        });

        ambientModeAnimator.start();                                      // begin the breathing animation
    }

    /**
     * Stops the AmbientMode breathing animation and cleans up.
     *
     * @returns void — cancels and clears the animator as a side effect.
     */
    private void _stopAmbientModeEffect() {                         // stops breathing pulse animation
        if (ambientModeAnimator == null) return;                        // nothing running, nothing to stop

        ambientModeAnimator.removeAllListeners();                        // detach lifecycle listeners
        ambientModeAnimator.removeAllUpdateListeners();                  // detach frame listeners
        ambientModeAnimator.cancel();                                    // stop the animation
        ambientModeAnimator.end();                                       // finalize animator state
        ambientModeAnimator = null;                                      // release the reference
    }

    /**
     * Stores the parfum-mode remaining minutes relayed by the Arduino
     * ('pTTTT' packet, 0 = inactive). Called by DATAr on the UI thread.
     * The value itself is only read when the user long-presses the
     * diffuser icon; the icon tint follows the status packet (PARFUM).
     *
     * @param minutes Remaining minutes, 0-360.
     * @returns void — commits the new value, logging a transition if changed.
     */
    public void applyParfumRemaining(int minutes) {                 // stores parfum-mode remaining minutes
        if (minutes != parfumRemainingMin) {                            // value actually changed
            Main._Console(false, "◄◄", "DIFFUSER PARFUM [{#C}" + parfumRemainingMin
                    + "min{##}] -> [{#C}" + minutes + "min{##}]");      // log the transition
        }
        parfumRemainingMin = minutes;                                    // commit the new value
    }

    /**
     * Stores the diffuser force-shutdown lock state relayed by
     * TELEM_DIFFUSER_STATUS's forced_shutdown field. Called by DATAr on the
     * UI thread. Read by DiffuserUsagePopup to show the locked banner.
     *
     * @param active Whether the lock is currently engaged.
     * @returns void — commits the new value, logging a transition if changed.
     */
    public void applyDiffuserForceShutdown(boolean active) {        // stores diffuser force-shutdown lock state
        if (active != diffuserForceShutdownActive) {                    // value actually changed
            Main._Console(false, "◄◄", "DIFFUSER FORCE SHUTDOWN [{#C}"
                    + (active ? "ENGAGED" : "CLEARED") + "{##}]");       // log the transition
        }
        diffuserForceShutdownActive = active;                            // commit the new value
    }

    /**
     * Stores the diffuser usage/refill stats relayed by the Arduino ('u'
     * packet) and updates the top-left refill badge: icon tint, percent
     * text, and the bottom fill bar's width (fraction of the 34dp track
     * defined in activity_main.xml). Called by DATAr on the UI thread.
     *
     * With no refill history yet (refillCount == 0) or no valid average
     * (avgMin == 0) there's no real percentage to show - rather than an
     * alarming empty bar or a cold "N/A", this assumes the best (full bar,
     * healthy tint) and labels it "LEARN": the diffuser hasn't completed a
     * full refill cycle yet, so it's still building the history this
     * estimate depends on.
     *
     * @param accumMin     Effective (mode-weighted) minutes run since the last refill.
     * @param avgMin       Rolling average of completed refill cycles, minutes.
     * @param refillCount  Valid entries in the rolling history, 0-10.
     * @param totalRefills Lifetime refill count (not surfaced in this badge yet).
     * @returns void — updates state and refill badge UI as a side effect.
     */
    public void applyDiffuserUsage(int accumMin, int avgMin, int refillCount, int totalRefills) { // updates diffuser refill badge state
        // No console spam here - this rides every periodic Ds/Dc poll while
        // reachable, so it would fire continuously during normal operation.
        // The same numbers are already shown on demand via the "DIFFUSER
        // usage" section of SmartTV's own debug dump (DBG -> DIFFUSER).
        // Log.v() instead (adb-only, invisible in the UI either way) - this
        // is exactly the kind of high-frequency detail that doesn't belong
        // in the in-app console but is genuinely useful when chasing a
        // refill-percent/history bug with a cable plugged in.
        Log.v(TAG, "applyDiffuserUsage(accumMin=" + accumMin + " avgMin=" + avgMin
                + " refillCount=" + refillCount + " totalRefills=" + totalRefills + ")"); // verbose log of raw input

        // Piggyback onto the widget's own cache - see WidgetScheduling.pushLiveUpdate()'s
        // doc. Same "still learning" guard and refill-percent formula
        // WidgetStatusFetcher._diffuserPercent() uses, kept independent of
        // this method's own diffuserRefillPercent field below (that one
        // already special-cases NO_WATER as an override - see the currentDiffuser
        // check right after this block - the widget's OOW handling instead
        // lives in WidgetScheduling.applyDiffuserState(), fed by the noWater
        // flag from applyStatus(), so pushing the raw percent here is correct
        // even during an OOW state).
        Integer widgetPct = (refillCount == 0 || avgMin <= 0) ? null
                : Math.max(0, Math.min(100, 100 - (accumMin * 100 / avgMin))); // compute widget percent, null while learning
        WidgetScheduling.pushLiveUpdate(Main, null, null, widgetPct, null, Main._UDP_Available() ? "WIFI" : "CLOUD"); // refresh widget cache

        // Keep the raw fields around too, not just the rounded percent -
        // DiffuserUsagePopup (long-press on the badge) reads these directly.
        diffuserUsageAccumMin     = accumMin;                            // commit raw accum minutes
        diffuserUsageAvgMin       = avgMin;                              // commit raw average minutes
        diffuserUsageRefillCount  = refillCount;                         // commit raw refill count
        diffuserUsageTotalRefills = totalRefills;                        // commit raw lifetime total

        int trackWidthPx = Math.round(34 * Main.getResources().getDisplayMetrics().density); // full track width in px
        android.view.ViewGroup.LayoutParams lp = STS_View_DiffuserRefillFill.getLayoutParams(); // fill bar's layout params

        // Out of water overrides the math entirely, and must be checked before
        // anything below. The firmware banks the dry cycle and resets its usage
        // accumulator the moment OOW is actually detected (see the "wasFast"
        // confirmed-dry branch -> USAGE::finalizeRefillCycle() in the diffuser
        // .ino), so the very next 'u' packet after a real OOW event reports
        // accumMin ~= 0 - which the percent formula below reads as "just
        // refilled, 100% left" if left unchecked. That's precisely backwards:
        // the diffuser needs water RIGHT NOW. currentDiffuser is already the
        // ground-truth OOW signal (drives the diffuser icon + vibrate alert
        // elsewhere in this class, from the 's' status push) - trust it over
        // this badge's own accumMin/avgMin math whenever they disagree.
        if (currentDiffuser == STS_Diffuser.NO_WATER) {                 // trust the ground-truth OOW signal over the math
            diffuserRefillPercent = 0;                                    // force percent to 0
            int red = ContextCompat.getColor(Main, R.color.status_off_red); // OOW alert color
            STS_Text_DiffuserRefillPercent.setText(R.string.status_no_water); // "NO WATER" text
            STS_Text_DiffuserRefillPercent.setTextColor(red);              // apply alert color
            STS_IMG_DiffuserRefillIcon.setColorFilter(red);                // apply alert color to icon
            STS_View_DiffuserRefillFill.setBackgroundColor(red);           // apply alert color to fill bar
            lp.width = 0;                                                  // collapse fill bar to empty
            STS_View_DiffuserRefillFill.setLayoutParams(lp);               // apply the collapsed width
            return;                                                        // OOW handling is complete, skip the math below
        }

        if (refillCount == 0 || avgMin <= 0) {                           // no history yet to estimate from
            diffuserRefillPercent = -1;                                   // sentinel: no real estimate
            int healthy = ContextCompat.getColor(Main, R.color.status_on_green); // optimistic "learning" tint
            int muted   = ContextCompat.getColor(Main, R.color.text_muted_grey); // muted label color
            STS_Text_DiffuserRefillPercent.setText(R.string.status_learning); // "LEARN" text
            STS_Text_DiffuserRefillPercent.setTextColor(muted);            // muted label color
            STS_IMG_DiffuserRefillIcon.setColorFilter(healthy);            // healthy icon tint
            STS_View_DiffuserRefillFill.setBackgroundColor(healthy);       // healthy fill bar tint
            lp.width = trackWidthPx;                                       // full-width fill bar (assume the best)
            STS_View_DiffuserRefillFill.setLayoutParams(lp);               // apply the full width
            return;                                                        // learning-state handling is complete
        }

        int percent = Math.max(0, Math.min(100, 100 - (accumMin * 100 / avgMin))); // clamp computed refill-remaining percent
        diffuserRefillPercent = percent;                                  // commit the computed percent

        int colorRes = (percent > 50) ? R.color.status_on_green
                     : (percent > 20) ? R.color.status_ready_yellow
                     : R.color.status_off_red;                            // pick tint by percent tier
        int color = ContextCompat.getColor(Main, colorRes);              // resolve the tier color

        STS_Text_DiffuserRefillPercent.setText(percent + "%");           // show the numeric percent
        STS_Text_DiffuserRefillPercent.setTextColor(color);               // apply tier color to text
        STS_IMG_DiffuserRefillIcon.setColorFilter(color);                 // apply tier color to icon
        STS_View_DiffuserRefillFill.setBackgroundColor(color);            // apply tier color to fill bar
        lp.width = Math.round(trackWidthPx * (percent / 100f));           // scale fill bar width to the percent
        STS_View_DiffuserRefillFill.setLayoutParams(lp);                  // apply the scaled width
    }

    /**
     * Stores the diffuser's full refill-cycle history ('Dh' packet,
     * requested on demand via DATAs.sendDiffuserHistory() - not part of
     * the periodic status push). Oldest cycle first; entries beyond count
     * are unused. No dedicated history view exists yet - values are just
     * stored here (and logged to the console) for now.
     *
     * @param count   Valid entries, 0-10.
     * @param minutes 10-slot array, minutes per completed cycle, oldest first.
     * @returns void — stores the history and logs it to the console.
     */
    public void applyDiffuserHistory(int count, int[] minutes) {    // stores full refill-cycle history
        diffuserHistoryCount = count;                                    // commit the valid-entry count
        System.arraycopy(minutes, 0, diffuserHistoryMin, 0, Math.min(minutes.length, diffuserHistoryMin.length)); // copy the history array

        StringBuilder sb = new StringBuilder();                          // builds a comma-joined summary for the console
        for (int i = 0; i < count; i++) {                                 // walk every valid history entry
            if (i > 0) sb.append(", ");                                   // comma-separate entries
            sb.append(diffuserHistoryMin[i]).append("min");              // append this entry's minutes
        }
        Main._Console(false, "◄◄", "DIFFUSER HISTORY [{#C}" + count + "/10{##}] " + sb); // log the full history summary
    }

    /**
     * Flashes the diffuser icon brighter for a moment, as a visual
     * companion to {@link #_vibrateNoWater()}'s haptic ping. Pulses base
     * -&gt; white -&gt; base a couple of times, then settles back on the
     * resting NO_WATER tint.
     *
     * @returns void — starts an animation as a side effect.
     */
    private void _glowDiffuserIcon() {                              // flashes diffuser icon brighter on NO_WATER
        if (diffuserGlowAnimator != null) diffuserGlowAnimator.cancel(); // cancel any in-flight glow

        final int baseColor = ContextCompat.getColor(Main, R.color.status_no_water_blue); // resting NO_WATER tint
        final ArgbEvaluator evaluator = new ArgbEvaluator();             // color interpolator for the pulse

        diffuserGlowAnimator = ValueAnimator.ofFloat(0, 1);              // drives the pulse progress, 0-1
        diffuserGlowAnimator.setDuration(200);        // one pulse leg
        diffuserGlowAnimator.setRepeatCount(3);        // base->white->base->white->base
        diffuserGlowAnimator.setRepeatMode(ValueAnimator.REVERSE);      // ping-pong between base and white

        diffuserGlowAnimator.addUpdateListener(anim -> {                 // on each animation frame
            float frac  = (float) anim.getAnimatedValue();                // current pulse progress
            int   color = (int) evaluator.evaluate(frac, baseColor, Color.WHITE); // interpolate between base and white
            STS_IMG_Diffuser.setColorFilter(color);                       // apply the interpolated color
        });
        diffuserGlowAnimator.addListener(new AnimatorListenerAdapter() { // detects animation completion
            @Override
            public void onAnimationEnd(Animator animation) {              // fires when the pulse sequence finishes
                STS_IMG_Diffuser.setColorFilter(baseColor);                // settle back on the resting tint
                diffuserGlowAnimator = null;                               // release the animator reference
            }
        });

        diffuserGlowAnimator.start();                                     // begin the glow pulse sequence
    }

    /**
     * Fires 3 short pulses to alert the user the diffuser is out of
     * water. Called once per transition into NO_WATER (the identical-
     * packet bail-out above prevents repeat buzzing on every ping).
     *
     * @returns void — vibrates the device as a side effect, if supported.
     */
    @SuppressWarnings("deprecation") // vibrate(long[],int) is the only API available below minSdk 21's ceiling of API 26 (O), where VibrationEffect was introduced
    private void _vibrateNoWater() {                                // fires haptic pulses on NO_WATER transition
        Vibrator vib = ContextCompat.getSystemService(Main, Vibrator.class); // resolve the vibrator service
        if (vib == null || !vib.hasVibrator()) return;                  // no vibrator available on this device

        long[] pattern = {0, 80, 120, 80, 120, 80}; // wait, buzz, gap, buzz, gap, buzz

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {           // modern API available
            vib.vibrate(VibrationEffect.createWaveform(pattern, -1));   // play the pattern via VibrationEffect
        } else {                                                          // legacy device
            vib.vibrate(pattern, -1);                                    // play the pattern via the deprecated API
        }
    }

    /**
     * Writes the AmbientMode badge's value label. "N/A" is only ever
     * shown before {@link #hasAmbientStatus} flips true (i.e. before the
     * first status packet); after that the badge always reflects the real
     * enum state, including OFF.
     *
     * @param mode AmbientMode state to render.
     * @returns void — updates {@code STS_Text_AmbientStatus} as a side effect.
     */
    private void _updateAmbientStatusText(STS_AmbientMode mode) {   // writes AmbientMode badge label
        if (STS_Text_AmbientStatus == null) return;                     // view not bound yet

        if (!hasAmbientStatus) {                                         // no status packet has ever arrived
            STS_Text_AmbientStatus.setText("N/A");                       // show not-yet-known placeholder
            return;                                                       // nothing further to do
        }

        switch (mode) {                                                   // map the real enum state to display text
            case ON:    STS_Text_AmbientStatus.setText("ON");    break;
            case READY: STS_Text_AmbientStatus.setText("RDY");   break;
            default:    STS_Text_AmbientStatus.setText("OFF");   break;
        }
    }

    // ========================================================
    //  Temperature / Humidity animated update
    // ========================================================

    /**
     * Animates a temperature or humidity TextView from an old value to a
     * new value over 2 seconds, with a smaller coloured suffix.
     *
     * @param textView    Target TextView to update.
     * @param startValue  Previous numeric value (animate from here).
     * @param endValue    New numeric value (animate to here).
     * @param suffix      Unit string e.g. " °c" or " %".
     * @param suffixColor ARGB colour int for the suffix.
     * @returns void — starts an animation as a side effect.
     */
    private void _animateTempHum(TextView textView,
                                  int startValue, int endValue,
                                  String suffix, int suffixColor) {   // animates a temp/hum text value
        ValueAnimator anim = ValueAnimator.ofInt(startValue, endValue); // drives the numeric count-up/down
        anim.setDuration(2000);                                          // over 2 seconds

        anim.addUpdateListener(a -> {                                    // on each animation frame
            int   val      = (int) a.getAnimatedValue();                  // current animated integer value
            String full    = val + suffix;                                // full display string with unit suffix
            int   valLen   = String.valueOf(val).length();                // length of the numeric portion only

            SpannableString sp = new SpannableString(full);               // styled string for differential suffix styling
            // Suffix: smaller (85%) and coloured
            sp.setSpan(new RelativeSizeSpan(0.85f),
                    valLen, full.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE); // shrink the suffix portion
            sp.setSpan(new ForegroundColorSpan(suffixColor),
                    valLen, full.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE); // color the suffix portion

            textView.setText(sp);                                         // apply the styled text
        });

        anim.start();                                                     // begin the count animation
    }

    // ========================================================
    //  Lux animated update
    // ========================================================

    /**
     * Animates the lux TextView, showing the bar-glyph rating counting up
     * to its new value over 2 seconds.
     *
     * @param luxStart Previous lux value.
     * @param luxEnd   New lux value.
     * @returns void — starts an animation as a side effect.
     */
    private void _animateLux(int luxStart, int luxEnd) {            // animates lux rating text transition
        ValueAnimator luxAnim = ValueAnimator.ofInt(luxStart, luxEnd); // drives the lux count-up/down
        luxAnim.setDuration(2000);                                       // over 2 seconds
        luxAnim.addUpdateListener(a -> {                                  // on each animation frame
            int lux = (int) a.getAnimatedValue();                         // current animated lux value

            String ratingText = getLuxRating(lux);                        // bar-glyph rating for this lux value
            SpannableString sp = new SpannableString(ratingText);        // styled string for bold rendering
            sp.setSpan(new StyleSpan(Typeface.BOLD),
                    0, ratingText.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE); // bold the whole rating string

            STS_Text_Lux.setText(sp);                                     // apply the styled rating text
        });
        luxAnim.start();                                                  // begin the count animation
    }

    // ========================================================
    //  Intensity bar visualization helper
    // ========================================================

    /**
     * Converts a lux level (1-4) to a visual brightness rating.
     *
     * 1 -&gt; ▱▱▱, 2 -&gt; ▰▱▱, 3 -&gt; ▰▰▱, 4 -&gt; ▰▰▰
     *
     * @param lux Lux level to convert.
     * @returns The bar-glyph rating string.
     */
    private String getLuxRating(int lux) {                         // converts lux level to bar-glyph rating string
        int level = Math.max(1, Math.min(4, lux)) - 1;                  // clamp lux into [1,4], convert to 0-based level

        StringBuilder sb = new StringBuilder();                         // accumulates the bar-glyph string

        for (int i = 0; i < level; i++) {                                // filled bars
            sb.append("▰");                                              // append one filled bar glyph
        }

        for (int i = level; i < 3; i++) {                                 // remaining empty bars
            sb.append("▱");                                              // append one empty bar glyph
        }

        return sb.toString();                                            // return the finished rating string
    }

    // ========================================================
    //  Boolean accessors  (used by LED, SET, DATAs, Main)
    // ========================================================

    /**
     * Reports whether Ambilight is currently ON. LED uses this to block
     * selection during rainbow mode.
     *
     * @returns True if Ambilight is currently ON.
     */
    public boolean isAmbilightOn() {                                // true while Ambilight is active
        return currentAmbilight == STS_Ambilight.ON;                    // compare against the ON enum value
    }

    /**
     * Reports whether TV is currently ON. LED uses this to decide HB
     * dual-colour rendering.
     *
     * @returns True if TV is currently ON.
     */
    public boolean isTvOn() {                                       // true while TV is on
        return currentTv == STS_Tv.ON;                                   // compare against the ON enum value
    }

    /**
     * Reports whether the LED strip is currently enabled. SET uses this
     * to label the Enable/Disable button.
     *
     * @returns True if the LED strip is currently enabled (ON).
     */
    public boolean isEnabled() {                                    // true while LED strip is enabled
        return currentEnableDisable == STS_EnableDisable.ON;             // compare against the ON enum value
    }

    /**
     * Returns the current enable/disable state. DATAs.sendEnableDisable()
     * uses this for logging.
     *
     * @returns Current STS_EnableDisable enum value.
     */
    public STS_EnableDisable getEnableDisable() {                  // returns current enable/disable enum
        return currentEnableDisable;                                     // expose the current state
    }
}

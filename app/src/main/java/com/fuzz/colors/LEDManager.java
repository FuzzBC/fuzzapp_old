package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        LEDManager.java
 * Description: Alias: LED. All LED-related state and UI logic:
 *                • LED colour storage (LED_Color[][3])
 *                • LED selection (LED_Selected[])
 *                • Dual-colour list (load / save / create buttons)
 *                • Brightness SeekBar binding
 *                • Per-LED button click / long-click listeners
 *                • Animated colour transitions on each button
 *                • Random dual-colour generation (shake support)
 *
 *              How to use:
 *                1.  Instantiate in Main.onCreate() AFTER setContentView():
 *                        LED = new LEDManager(this, DATAs, STS, SET);
 *
 *                2.  Call from Main.onCreate() – sets up every view:
 *                        LED.init();
 *
 *                3.  Methods called by DATAr (DataReceive) when packets arrive:
 *                        LED.updateColor(ledIndex, r, g, b)
 *                        LED.setBrightnessProgress(value)
 *                        LED.setMaxBrightness(value)
 *                        LED.addDualColor(r1, g1, b1, r2, g2, b2)
 *
 *                4.  Methods called by Main (onSensorChanged) for shake:
 *                        LED.getRandDualColorHex()
 *                        LED.reloadRandDualColor()
 *
 *              References used here (short aliases):
 *                Main  = MainActivity
 *                DATAs  = DataSend
 *                DATAr  = DataReceive
 *                LED   = LEDManager   (this class)
 *                SET   = SettingsManager
 *                STS   = StatusManager
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.content.Context;                                       // context for SharedPreferences/system services
import android.content.SharedPreferences;                             // persisted dual-color list storage
import android.graphics.Color;                                        // color math (HSV, ARGB channel extraction)
import android.graphics.Paint;                                        // strikethrough flag for the locked SaveDual button
import android.graphics.Typeface;                                     // bold typeface for popup headers/labels
import android.graphics.drawable.ColorDrawable;                       // transparent popup-window background
import android.graphics.drawable.Drawable;                            // generic drawable type
import android.graphics.drawable.GradientDrawable;                    // rounded/gradient button + card backgrounds
import android.graphics.drawable.InsetDrawable;                       // wrapped drawable type _getGradient() unwraps
import android.os.Build;                                              // SDK version gating for @RequiresApi
import android.text.InputFilter;                                      // 0-255 clamp filter for RGB EditTexts
import android.text.InputType;                                        // numeric input type for RGB EditTexts
import android.text.Spannable;                                        // span placement flags
import android.text.SpannableStringBuilder;                           // builds the tinted "BRIGHTNESS" label
import android.text.style.ForegroundColorSpan;                        // color span for the brightness label
import android.util.TypedValue;                                       // sp-unit text size helper
import android.view.Gravity;                                          // view/layout alignment constants
import android.view.View;                                             // base view type used throughout
import android.view.ViewGroup;                                        // generic view container type
import android.view.WindowManager;                                    // popup window dim-behind + bad-token exception
import android.view.animation.DecelerateInterpolator;                 // ease-out curve for the popup entrance animation
import android.widget.Button;                                         // LED buttons, action buttons, dual-color swatches
import android.widget.EditText;                                       // custom RGB input fields
import android.widget.FrameLayout;                                    // random-swatch glow slot container
import android.widget.LinearLayout;                                   // generic vertical/horizontal layout container
import android.widget.PopupWindow;                                    // the Dual Color popup itself
import android.widget.ScrollView;                                     // scrollable wrapper for the saved-pairs grid
import android.widget.TextView;                                       // text labels throughout

import com.flask.colorpicker.ColorPickerView;                         // vendored color-wheel picker widget
import com.flask.colorpicker.builder.ColorPickerDialogBuilder;        // builder for the color-picker dialog
import com.xw.repo.BubbleSeekBar;                                     // brightness slider widget

import java.util.ArrayList;                                           // saved dual-color list backing store
import java.util.Random;                                              // random startup colors + random dual-color pairs

import android.animation.ArgbEvaluator;                               // interpolates between two ARGB colors
import android.animation.ValueAnimator;                               // drives every color crossfade/pulse animation
import android.util.Log;                                              // diagnostic logging throughout

import androidx.annotation.RequiresApi;                               // marks the API-M-only brightness label method

public class LEDManager {                                             // all LED-related state and UI logic

    private static final String TAG = "LED_MGR";                     // logcat tag for this class

    // --------------------------------------------------------
    // Constants – must match Arduino firmware
    // --------------------------------------------------------
    /** Total number of logical LEDs (includes 1 fake HB entry) */
    public final int LED_TOTAL         = 61;                         // total logical LED count, including the HB slot

    /**
     * Index of the HeartBeat (HB) virtual LED.
     * = LED_TOTAL - 1
     */
    public final int LED_HB            = LED_TOTAL - 1;              // index of the virtual HeartBeat LED

    /** Number of LEDs dedicated to Ambilight (first N LEDs) */
    public final int LED_AMBILIGHT     = 30;                         // count of LEDs reserved for Ambilight capture

    /** Maximum brightness value the SeekBar can reach */
    public final int LED_MAX_BRIGHTNESS = 100;                       // brightness slider's upper bound

    /**
     * LED indices used as the Left / Right context for dual-colour mode.
     * [0] = LEFT context LED index
     * [1] = RIGHT context LED index
     */
    public final int[] LED_DUALCOLOR_CONTEXT = {41, 40};             // {left, right} LED indices for dual-color context

    /**
     * Hard-split angle (degrees) for the circular swatches in
     * LED_BTN_DualColor[]. 0 = left/right, 90 = top/bottom.
     * Needs DualColorDrawable to render - XML <shape><gradient> and
     * GradientDrawable.Orientation are both locked to multiples of 45.
     */
    public final float DUAL_BTN_SPLIT_ANGLE_DEG = 15f;               // split angle for dual-color swatch drawables

    /** Diameter (dp) of each saved-pair circular swatch in the grid (index 1..N). */
    public final int DUAL_BTN_SIZE_DP = 56;                          // saved-pair swatch diameter, dp

    /** Diameter (dp) of the RANDOM button (index 0) - bigger, it's the one hero action up top. */
    public final int DUAL_BTN_RANDOM_SIZE_DP = 72;                   // RANDOM swatch diameter, dp

    /** Saved-pair swatches per row in the popup's grid. */
    public final int DUAL_BTN_GRID_COLUMNS = 3;                      // saved-pairs grid column count

    // --------------------------------------------------------
    // Channel index helpers
    // --------------------------------------------------------
    /** Index for Red channel in LED_Color[i][channel] */
    public final int _R = 0;                                          // red channel index
    /** Index for Green channel */
    public final int _G = 1;                                          // green channel index
    /** Index for Blue channel */
    public final int _B = 2;                                          // blue channel index

    // --------------------------------------------------------
    // State arrays
    // --------------------------------------------------------
    /**
     * Stores the current R/G/B of every LED.
     * Access: LED_Color[ledIndex][_R / _G / _B]
     */
    public int[][] LED_Color    = new int[LED_TOTAL][3];             // current RGB of every LED, [index][channel]

    /**
     * Selection state of every LED.
     * true = selected (will receive the next colour/brightness command).
     */
    public boolean[] LED_Selected = new boolean[LED_TOTAL];          // selection state of every LED

    // --------------------------------------------------------
    // Selected-LED stroke effect (synchronised breathing pulse)
    // --------------------------------------------------------
    /** Duration (ms) for one half-cycle (dim→bright or bright→dim) of the pulse. */
    private static final long SELECT_STROKE_CYCLE_MS = 1200L;        // one half-cycle of the selection pulse, ms

    /** Stroke width (dp) - fixed, never animated. Same value used for the normal outline. */
    private static final int SELECT_STROKE_WIDTH_DP = 2;             // selection stroke width, dp

    /** Min/max alpha (0-255) the stroke breathes between. */
    private static final int SELECT_STROKE_ALPHA_MIN = 60;           // minimum pulse alpha
    private static final int SELECT_STROKE_ALPHA_MAX = 255;          // maximum pulse alpha

    /** Indices of all currently-selected LEDs whose stroke follows the shared pulse. */
    private final java.util.Set<Integer> LED_SelectPulseSet = new java.util.HashSet<>(); // set of LED indices following the shared pulse

    /**
     * Single shared animator driving every selected LED's stroke alpha in
     * phase. One instance (not one per-button) is what keeps buttons
     * selected at different times in sync - they all read the same
     * animated value on each frame instead of restarting their own clock.
     */
    private ValueAnimator LED_SelectPulseAnim;                       // the single shared selection-pulse animator

    // --------------------------------------------------------
    // Dual-colour list
    // --------------------------------------------------------
    /**
     * Saved dual-colour pairs as hex strings: "RRGGBB.RRGGBB"
     * Loaded from / saved to SharedPreferences ("FuZz_DualColor").
     */
    public ArrayList<String> LED_DualColorList = new ArrayList<>();  // saved dual-color pairs, "RRGGBB.RRGGBB" per entry

    /**
     * Hex string for the next random dual colour (12 chars: LLLLLLRRRRRR).
     * Refreshed after each shake or random-button press.
     */
    public String LED_RandDualColor;                                 // current random dual-color hex, LLLLLLRRRRRR

    // --------------------------------------------------------
    // Views
    // --------------------------------------------------------
    /** One button per LED (mapped by resource id "_btn_led_i") */
    public Button[] LED_BTN_Leds        = new Button[LED_TOTAL];     // per-LED swatch buttons

    /** Dual-colour selection buttons (dynamic, rebuilt on change) */
    public Button[] LED_BTN_DualColor   = new Button[LED_TOTAL];     // dual-color popup swatch buttons (index 0 = random)

    /**
     * Root container for the SAVED-pairs grid inside the currently-open Dual
     * Color popup - one child row per 3 swatches, built entirely in Java
     * (see showDualColorPopup(), same "card language" as ParfumPopup /
     * TestModePopup / DiffuserUsagePopup - no XML layout file). Null while
     * the popup is closed; _dualColorCreate() only rebuilds when non-null.
     */
    private LinearLayout dualColorPopupContainer = null;             // saved-pairs grid container, null while popup closed

    /** Slot the RANDOM button (index 0) is injected into (the innermost ring of the glow stack), or null while closed. */
    private FrameLayout dualColorRandomSlot = null;                  // RANDOM button's glow-ring slot, null while popup closed

    /** The currently-open Dual Color popup, or null while closed. */
    private PopupWindow dualColorPopup = null;                       // the currently-open popup instance, or null

    /** Deselects all LEDs */
    public Button LED_BTN_DeselectALL;                               // deselect-all button

    /** Sets all LEDs to black (off) */
    public Button LED_BTN_LedsOFF;                                   // all-LEDs-off button

    /** Selects all LEDs */
    public Button LED_BTN_SelectALL;                                 // select-all button

    /** Opens the colour-picker dialog */
    public Button LED_BTN_ColorPicker;                               // opens the color-wheel dialog

    /** Sends the custom RGB values entered in the EditText fields */
    public Button LED_BTN_SendColor;                                 // sends the custom RGB fields' values

    /** Saves the current dual-colour pair */
    public Button LED_BTN_SaveDual;                                  // saves the current dual-color context

    /**
     * Custom RGB input fields.
     * [_R]=0 red, [_G]=1 green, [_B]=2 blue (0-255)
     */
    public EditText[] LED_EDIT_CustomRGB = new EditText[3];          // custom RGB input fields, indexed by channel

    /** RGB row container (_rgbS) - fixed anchor so the slider popup always opens in the same spot */
    private LinearLayout LED_ROW_RgbInputs;                          // RGB row container, anchors the slider popup

    /** Brightness slider (BubbleSeekBar library) */
    public BubbleSeekBar LED_Brightness;                             // brightness slider widget

    /** − stepper button next to the brightness SeekBar */
    private TextView LED_BrightnessStepMinus;                        // brightness decrement stepper

    /** + stepper button next to the brightness SeekBar */
    private TextView LED_BrightnessStepPlus;                         // brightness increment stepper

    /** Numeric value display between the steppers */
    private TextView LED_BrightnessValue;                            // numeric brightness value label

    /** Text label showing current brightness value */
    public android.widget.TextView LED_BrightnessText;               // "BRIGHTNESS" section label

    /** Alignment-hint icons next to the COM/dual button columns (tinted to match theme) */
    private android.widget.ImageView LED_Icon_Bed;                   // bed alignment-hint icon
    private android.widget.ImageView LED_Icon_Lamp;                  // lamp alignment-hint icon

    /** Heartbeat pattern view for HB LED (replaces button _btn_led_60) */
    public HeartbeatPatternView LED_HeartbeatPattern;                // custom view rendering the HB LED's pattern

    /** Locally replays the firmware's HB effect animation onto LED_HeartbeatPattern while the TV is on. */
    public HBEffectSimulator HBFx;                                   // local HB animation replay engine

    /**
     * HB's real right-half colour, as reported by the firmware's own wire
     * index 61 (see _setColorNow()) - a synthetic index, not a real
     * LED_TOTAL slot, always sent alongside real index 60 (LED_HB, the
     * left/single colour) whenever HB's actual pixels change. Read
     * directly off the physical strip on the firmware side (AppLink.cpp's
     * flushColorSync()), never inferred from the HB_Dual setting, which
     * can disagree with what's actually lit (e.g. toggled from Settings
     * alone, with nothing re-colouring the strip). Compared against
     * LED_Color[LED_HB] to decide dual-vs-solid - see updateHeartbeatPattern().
     */
    private int _hbRightR, _hbRightG, _hbRightB;                     // HB's real right-half color channels

    /** Synthetic wire index for HB's right-half colour - see _hbRightR/G/B. */
    private static final int LED_HB_RIGHT_WIRE = 61;                 // synthetic wire index for HB's right half

    /**
     * Returns HB's real right-half colour {r,g,b} - see _hbRightR/G/B.
     * Called by: HBEffectSimulator.baseColorAt(), so its own dual/single
     * decision during an active animation agrees with updateHeartbeatPattern()'s
     * once the animation ends, instead of the two disagreeing (the old
     * SET.getHBDualValue()-based version could show a correct colour while
     * animating and then flip to a different one the moment it stopped).
     *
     * @returns int[]{r,g,b} — HB's real right-half color.
     */
    public int[] getHbRightColor() {                                 // returns HB's real right-half color
        return new int[]{_hbRightR, _hbRightG, _hbRightB};             // package the three channels
    }

    /**
     * Sets BOTH real HB halves to the same colour - for HBEffectSimulator's
     * "keep a real recent colour" fallback writes (its own locally-computed
     * average, used when nothing else is updating HB - see its callers'
     * comments). Deliberately mirrors into _hbRightR/G/B too, not just
     * LED_Color[LED_HB]: without this, a simulator-driven update only ever
     * touched the left half, leaving the right half frozen at whatever a
     * real device push last reported - a stale/mismatched pair that then
     * reads as a false "dual" the next time updateHeartbeatPattern()/
     * baseColorAt() compare the two.
     *
     * @param r Red channel to apply to both HB halves.
     * @param g Green channel to apply to both HB halves.
     * @param b Blue channel to apply to both HB halves.
     * @returns void — sets both HB halves to the same color as a side effect.
     */
    public void setHbColorFallback(int r, int g, int b) {           // sets both HB halves to the same fallback color
        LED_Color[LED_HB][_R] = r;                                     // store the left-half red channel
        LED_Color[LED_HB][_G] = g;                                     // store the left-half green channel
        LED_Color[LED_HB][_B] = b;                                     // store the left-half blue channel
        _hbRightR = r; _hbRightG = g; _hbRightB = b;                   // mirror into the right-half channels too
    }

    // --------------------------------------------------------
    // References
    // --------------------------------------------------------
    /**
     * Main – used for:
     *   Main._Toast()        user-visible short messages
     *   Main._Console()      debug console log
     *   Main._ShakeButton()  shake animation helper
     *   Main.getResources()  resource look-up
     *   Main.getPackageName() dynamic id resolution
     */
    private final MainActivity Main;                                 // back-reference to the hosting activity

    /**
     * DATAs – all outgoing UDP commands triggered by user interaction.
     * Alias: DATAs (DataSend)
     */
    private final DataSend DATAs;                                    // outgoing command layer reference

    /**
     * STS – checked to guard actions when Ambilight is active.
     * Alias: STS (StatusManager)
     */
    private final StatusManager STS;                                 // status manager reference

    /**
     * SET – read for HB dual-colour setting (SET_HB_Dual).
     * Alias: SET (SettingsManager)
     */
    private final SettingsManager SET;                               // settings manager reference

    // --------------------------------------------------------
    // Constructor
    // --------------------------------------------------------
    /**
     * Creates the LED manager, wired to its collaborating subsystems.
     *
     * @param main  Running MainActivity (alias: Main).
     * @param udps  DataSend instance      (alias: DATAs).
     * @param sts   StatusManager instance (alias: STS).
     * @param set   SettingsManager instance (alias: SET).
     */
    public LEDManager(MainActivity main, DataSend udps,
                      StatusManager sts, SettingsManager set) {       // stores the subsystem references this class collaborates with
        this.Main = main;                                              // store the activity back-reference
        this.DATAs = udps;                                             // store the sender reference
        this.STS  = sts;                                               // store the status manager reference
        this.SET  = set;                                               // store the settings manager reference
    }

    // ========================================================
    //  Initialisation  (call from Main.onCreate)
    // ========================================================

    /**
     * Bind all LED-related views and attach listeners.
     * Must be called once, after setContentView() in Main.
     *
     * @returns void — initializes every LED-related view and listener as a side effect.
     */
    public void init() {                                              // initializes every LED-related view and listener
        _bindViews();                                                   // bind all findViewById() references
        HBFx = new HBEffectSimulator(this, STS, SET, LED_HeartbeatPattern); // construct the local HB animation replay engine
        _setupRgbInputs();                                              // wire the custom RGB input fields
        _setupButtonListeners();                                        // wire the top-level action buttons
        _setupLedButtons();                                             // wire every per-LED button
        _setupBrightnessBar();                                          // wire the brightness slider
        applyThemeColors();                                             // paint the initial theme

        // Load the saved dual-colour list. The button row itself now lives in
        // the Dual Color popup (showDualColorPopup()), not always-inflated,
        // so _dualColorCreate() here is a no-op until the popup first opens -
        // but LED_RandDualColor must exist regardless (the shake gesture and
        // getRandDualColorHex() read it any time, popup opened or not).
        _dualColorLoad();                                               // load the saved dual-color list from prefs
        _dualColorCreate();                                             // no-op until the popup first opens
        reloadRandDualColor();                                          // roll the initial random dual-color pair
        _deselectAll();                                                 // start with every LED deselected
    }

    // --------------------------------------------------------
    // View binding
    // --------------------------------------------------------
    /**
     * Binds every view reference this class owns via findViewById().
     *
     * @returns void — binds every LED-related view as a side effect.
     */
    private void _bindViews() {                                     // binds every LED-related view reference
        LED_BTN_DeselectALL  = Main.findViewById(R.id._btn_deselectall); // bind the deselect-all button
        LED_BTN_SelectALL    = Main.findViewById(R.id._btn_selectall);   // bind the select-all button
        LED_BTN_LedsOFF      = Main.findViewById(R.id._btn_ledsoff);     // bind the all-off button
        LED_BTN_ColorPicker  = Main.findViewById(R.id._btn_colorpicker); // bind the color-picker button
        LED_BTN_SendColor    = Main.findViewById(R.id._btn_sendcolor);   // bind the send-color button
        LED_BTN_SaveDual     = Main.findViewById(R.id._btn_savedual);    // bind the save-dual button
        LED_BrightnessStepMinus  = Main.findViewById(R.id._brightness_step_minus); // bind the brightness decrement stepper
        LED_BrightnessStepPlus   = Main.findViewById(R.id._brightness_step_plus);  // bind the brightness increment stepper
        LED_BrightnessValue      = Main.findViewById(R.id._brightness_value);      // bind the numeric brightness value label
        LED_BrightnessText   = Main.findViewById(R.id._brightness_text); // bind the brightness section label
        LED_Brightness       = Main.findViewById(R.id._brightness);      // bind the brightness slider
        LED_Icon_Bed         = Main.findViewById(R.id._LedAlign_BED_img); // bind the bed alignment-hint icon
        LED_Icon_Lamp        = Main.findViewById(R.id._LedAlign_lamp);   // bind the lamp alignment-hint icon
        LED_HeartbeatPattern = Main.findViewById(R.id._btn_led_60);      // bind the HB pattern view

        LED_EDIT_CustomRGB[_R] = Main.findViewById(R.id._rgbprint_0);   // bind the red input field
        LED_EDIT_CustomRGB[_G] = Main.findViewById(R.id._rgbprint_1);   // bind the green input field
        LED_EDIT_CustomRGB[_B] = Main.findViewById(R.id._rgbprint_2);   // bind the blue input field
    }

    // --------------------------------------------------------
    // RGB EditText setup (0-255 filter + Enter key)
    // --------------------------------------------------------
    /**
     * Initialise each RGB input field:
     *   • numeric-only input
     *   • InputFilter clamped to 0-255
     *   • Enter key clamps and closes keyboard
     *
     * @returns void — wires every RGB input field's filter/listeners as a side effect.
     */
    private void _setupRgbInputs() {                                // wires every RGB input field's filter/listeners
        LED_ROW_RgbInputs = Main.findViewById(
                Main.getResources().getIdentifier("_rgbS", "id", Main.getPackageName())); // bind the fixed anchor row

        for (int i = 0; i < 3; i++) {                                    // walk each of the 3 RGB channel fields
            final int z = i;                                              // captured channel index for lambdas below
            int id = Main.getResources().getIdentifier(
                    "_rgbprint_" + i, "id", Main.getPackageName());     // resolve this channel's view id
            LED_EDIT_CustomRGB[i] = Main.findViewById(id);               // bind the field
            LED_EDIT_CustomRGB[i].setText("0");                          // start at 0
            LED_EDIT_CustomRGB[i].setInputType(InputType.TYPE_CLASS_NUMBER); // numeric keyboard only

            // Accept only values 0-255
            LED_EDIT_CustomRGB[i].setFilters(new InputFilter[]{         // clamp typed input to 0-255
                (source, start, end, dest, dstart, dend) -> {            // filter callback for every edit
                    try {
                        int val = Integer.parseInt(
                                dest.toString() + source.toString());     // compute the resulting value
                        if (val >= 0 && val <= 255) return null; // accept
                    } catch (NumberFormatException ignored) {}           // non-numeric result - reject below
                    return ""; // reject
                }
            });

            // Clamp on Enter key
            LED_EDIT_CustomRGB[i].setOnKeyListener((v, keyCode, event) -> { // Enter-key handler
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN
                        && keyCode == android.view.KeyEvent.KEYCODE_ENTER) { // only react to a real Enter press
                    String text = LED_EDIT_CustomRGB[z].getText().toString(); // current field text
                    try {
                        int p = Math.max(0, Math.min(255,
                                Integer.parseInt(text)));                  // clamp the parsed value
                        LED_EDIT_CustomRGB[z].setText(String.valueOf(p)); // write the clamped value back
                    } catch (NumberFormatException e) {                  // unparsable text
                        LED_EDIT_CustomRGB[z].setText("0");               // fall back to 0
                    }
                    return true;                                          // consume the key event
                }
                return false;                                             // let other keys pass through
            });

            // No soft keyboard - value is only edited via the RgbChannelPopup slider.
            LED_EDIT_CustomRGB[i].setFocusable(false);                  // disable focus (no soft keyboard)
            LED_EDIT_CustomRGB[i].setFocusableInTouchMode(false);       // disable touch-mode focus too
            LED_EDIT_CustomRGB[i].setClickable(true);                   // but still tappable

            // Tap the R / G / B value -> glowing slider popup for that channel only.
            // Anchored to the whole row (fixed position, same spot for R/G/B) so it
            // doesn't jump around depending on which field was tapped. Live-updates
            // this field's text as the thumb moves; never sends UDP - the physical
            // Send button (_btn_sendcolor) is still what dispatches it.
            LED_EDIT_CustomRGB[i].setOnClickListener(v ->                // tap opens the channel slider popup
                new RgbChannelPopup(Main).show(LED_ROW_RgbInputs, z, _currentPendingRgb(), value ->
                        LED_EDIT_CustomRGB[z].setText(String.valueOf(value))) // live-update this field as the slider moves
            );
        }
    }

    /**
     * Reads the RGB values currently sitting in the pending custom-colour fields.
     *
     * @returns {r,g,b} currently sitting in the pending custom-colour fields (0 if unparsable).
     */
    private int[] _currentPendingRgb() {                           // reads the pending custom-colour fields' current values
        int[] out = new int[3];                                        // {r,g,b} accumulator
        for (int i = 0; i < 3; i++) {                                    // walk each channel field
            try {
                out[i] = Math.max(0, Math.min(255,
                        Integer.parseInt(LED_EDIT_CustomRGB[i].getText().toString()))); // parse and clamp
            } catch (NumberFormatException e) {                          // unparsable text
                out[i] = 0;                                               // fall back to 0
            }
        }
        return out;                                                     // return the resolved {r,g,b}
    }

    // --------------------------------------------------------
    // Top-level button listeners
    // --------------------------------------------------------
    /**
     * Wires every top-level LED action button (send/deselect/off/select/save/picker).
     *
     * @returns void — wires the top-level action buttons as a side effect.
     */
    private void _setupButtonListeners() {                         // wires every top-level LED action button

        // ── Send custom RGB ──────────────────────────────────
        LED_BTN_SendColor.setOnClickListener(v -> {                    // sends the custom RGB fields' values
            try {
                int r = Math.max(0, Math.min(255,
                        Integer.parseInt(LED_EDIT_CustomRGB[_R].getText().toString()))); // parse + clamp red
                int g = Math.max(0, Math.min(255,
                        Integer.parseInt(LED_EDIT_CustomRGB[_G].getText().toString()))); // parse + clamp green
                int b = Math.max(0, Math.min(255,
                        Integer.parseInt(LED_EDIT_CustomRGB[_B].getText().toString()))); // parse + clamp blue

                Main._Toast("CUSTOM RGB {R:" + r + " G:" + g + " B:" + b + " }"); // confirm to the user
                DATAs.sendSelectLed(LED_Selected, LED_TOTAL); // send selection first
                DATAs.sendColor(r, g, b);                                 // send the color command
                Main._Console(false, "►►",
                        "CUSTOM COLOR [R:{#R}" + r + "{##}] [G:{#G}"
                        + g + "{##}] [B:{#B}" + b + "{##}]");            // log the sent color
            } catch (NumberFormatException e) {                          // one of the fields was unparsable
                Main._Toast("Invalid RGB values entered.");              // tell the user
            }
        });

        // ── Deselect ALL ─────────────────────────────────────
        LED_BTN_DeselectALL.setOnClickListener(v -> {                  // deselect-all button handler
            if (STS.isAmbilightOn()) {                                   // guarded while Ambilight is capturing
                Main._Toast("{ AMBILIGHT ON }");                         // tell the user why nothing happened
            } else {                                                      // safe to act
                Main._Toast("[DESELECT ALL]");                           // confirm to the user
                _deselectAll();                                           // deselect every LED
            }
        });

        // ── LEDs OFF ─────────────────────────────────────────
        LED_BTN_LedsOFF.setOnClickListener(v -> {                      // all-LEDs-off button handler
            Main._Toast("[LEDs OFF]");                                  // confirm to the user
            DATAs.sendSelectLed(LED_Selected, LED_TOTAL);              // send selection first
            DATAs.sendColor(0, 0, 0);                                   // send black
            Main._Console(false, "►►", "LED's {#Y}OFF{##}");           // log the action
        });

        // ── Select ALL ───────────────────────────────────────
        LED_BTN_SelectALL.setOnClickListener(v -> {                    // select-all button handler
            if (STS.isAmbilightOn()) {                                   // guarded while Ambilight is capturing
                Main._Toast("{ AMBILIGHT ON }");                         // tell the user why nothing happened
            } else {                                                      // safe to act
                Main._Toast("[SELECT ALL]");                             // confirm to the user
                _selectAll();                                             // select every LED
            }
        });

        // ── Save Dual Colour ─────────────────────────────────
        LED_BTN_SaveDual.setOnClickListener(v -> {                     // save-dual-color button handler
            if (STS.isAmbilightOn()) {                                   // guarded while Ambilight is capturing
                Main._Toast("{ AMBILIGHT ON }");                         // tell the user why nothing happened
            } else {                                                      // safe to act
                Main._ShakeButton(LED_BTN_SaveDual, 500);                // tactile shake feedback
                Main._Toast("[SAVE DUAL COLOR]");                        // confirm to the user
                // Request current dual colour from Arduino (all -1 = GET)
                DATAs.sendDualColor(-1, -1, -1, -1, -1, -1);            // request the current dual color (GET form)
                _deselectAll();                                          // clear the LED selection
                // Bracketed "r,g,b" triplet, not the old "LEFT R:.. G:.. B:.."
                // wording - ConsoleAdapter._chipColors() auto-detects this
                // exact shape and paints the chip with the real colour
                // (same as DataReceive's incoming DUAL COLOR echo), instead
                // of three separately-tinted numbers that never read as one
                // swatch.
                Main._Console(false, "►►",
                        "DUAL COLOR ["
                        + LED_Color[LED_DUALCOLOR_CONTEXT[0]][_R] + ","
                        + LED_Color[LED_DUALCOLOR_CONTEXT[0]][_G] + ","
                        + LED_Color[LED_DUALCOLOR_CONTEXT[0]][_B] + "] -- ["
                        + LED_Color[LED_DUALCOLOR_CONTEXT[1]][_R] + ","
                        + LED_Color[LED_DUALCOLOR_CONTEXT[1]][_G] + ","
                        + LED_Color[LED_DUALCOLOR_CONTEXT[1]][_B] + "]"); // log the current dual-color context
            }
        });

        // ── Colour Picker dialog ─────────────────────────────
        LED_BTN_ColorPicker.setOnClickListener(v ->                    // opens the color-wheel dialog
            ColorPickerDialogBuilder
                .with(Main, R.style.DialogColorPicker)
                .initialColor(Color.rgb(255, 255, 255))                 // start at white
                .wheelType(ColorPickerView.WHEEL_TYPE.FLOWER)           // flower-style wheel
                .density(85)                                             // wheel density
                .noSliders()                                             // wheel only, no separate sliders
                .setOnColorChangedListener(selectedColor -> {           // live-preview callback while dragging
                    // Live preview: update EditText fields
                    LED_EDIT_CustomRGB[_R].setText(
                            String.valueOf(Color.red(selectedColor)));   // live-update the red field
                    LED_EDIT_CustomRGB[_G].setText(
                            String.valueOf(Color.green(selectedColor))); // live-update the green field
                    LED_EDIT_CustomRGB[_B].setText(
                            String.valueOf(Color.blue(selectedColor)));  // live-update the blue field
                })
                .setOnColorSelectedListener(selectedColor -> {          // confirmed-selection callback
                    // Confirmed: send colour via UDP
                    int r = Integer.parseInt(
                            LED_EDIT_CustomRGB[_R].getText().toString()); // read the confirmed red value
                    int g = Integer.parseInt(
                            LED_EDIT_CustomRGB[_G].getText().toString()); // read the confirmed green value
                    int b = Integer.parseInt(
                            LED_EDIT_CustomRGB[_B].getText().toString()); // read the confirmed blue value
                    DATAs.sendSelectLed(LED_Selected, LED_TOTAL);        // send selection first
                    DATAs.sendColor(r, g, b);                            // send the confirmed color
                    Main._Console(false, "►►",
                            "COLOR SET [R:{#R}" + r + "{##}][G:{#G}"
                            + g + "{##}][B:{#B}" + b + "{##}]");        // log the sent color
                })
                .build()
                .show()
        );
    }

    // --------------------------------------------------------
    // Per-LED button setup
    // --------------------------------------------------------
    /**
     * Initialise each LED button with a random preview colour,
     * mark it selected, and attach click / long-click listeners.
     *
     * @returns void — wires every per-LED button and seeds its startup color as a side effect.
     */
    private void _setupLedButtons() {                               // wires every per-LED button and seeds its startup color
        for (int i = 0; i < LED_TOTAL; i++) {                          // walk every logical LED
            final int z = i;                                            // captured index for lambdas below

            // Skip HB LED button setup - it's now a HeartbeatPatternView
            if (i == LED_HB) {                                          // the HB slot uses a custom view, not a Button
                // Assign a random startup colour for HB
                Random rnd = new Random();                               // random source for the startup color
                LED_Color[i][_R] = rnd.nextInt(256);                     // random red channel
                LED_Color[i][_G] = rnd.nextInt(256);                     // random green channel
                LED_Color[i][_B] = rnd.nextInt(256);                     // random blue channel
                updateColor(i, LED_Color[i][_R], LED_Color[i][_G], LED_Color[i][_B]); // apply it

                // Start selected
                _selectToggle(i);                                        // mark HB as selected initially

                // Click: toggle selection (unless Ambilight is active)
                LED_HeartbeatPattern.setOnClickListener(v -> {           // HB tap handler
                    if (!STS.isAmbilightOn()) _selectToggle(LED_HB);      // toggle selection unless Ambilight guards it
                });

                // Long-click: copy HB LED colour into the RGB fields
                LED_HeartbeatPattern.setOnLongClickListener(v -> {       // HB long-press handler
                    LED_EDIT_CustomRGB[_R].setText(
                            String.valueOf(LED_Color[LED_HB][_R]));      // copy red into the field
                    LED_EDIT_CustomRGB[_G].setText(
                            String.valueOf(LED_Color[LED_HB][_G]));      // copy green into the field
                    LED_EDIT_CustomRGB[_B].setText(
                            String.valueOf(LED_Color[LED_HB][_B]));      // copy blue into the field
                    Main._Toast("{ " + LED_Color[LED_HB][_R] + " "
                            + LED_Color[LED_HB][_G] + " " + LED_Color[LED_HB][_B] + " }"); // confirm to the user
                    return true;                                          // consume the long-press
                });

                continue;                                                // done with the HB slot, skip the normal button path
            }

            int id = Main.getResources().getIdentifier(
                    "_btn_led_" + i, "id", Main.getPackageName());      // resolve this LED's button id
            LED_BTN_Leds[i] = Main.findViewById(id);                    // bind the button
            LED_BTN_Leds[i].setBackgroundResource(R.drawable._btn_led); // apply the default LED swatch background

            // Assign a random startup colour
            Random rnd = new Random();                                  // random source for the startup color
            LED_Color[i][_R] = rnd.nextInt(256);                        // random red channel
            LED_Color[i][_G] = rnd.nextInt(256);                        // random green channel
            LED_Color[i][_B] = rnd.nextInt(256);                        // random blue channel
            updateColor(i, LED_Color[i][_R], LED_Color[i][_G], LED_Color[i][_B]); // apply it

            // Start selected
            _selectToggle(i);                                           // mark this LED as selected initially

            // Click: toggle selection (unless Ambilight is active)
            LED_BTN_Leds[i].setOnClickListener(v -> {                   // per-LED tap handler
                if (!STS.isAmbilightOn()) _selectToggle(z);              // toggle selection unless Ambilight guards it
            });

            // Long-click: copy this LED's colour into the RGB fields
            LED_BTN_Leds[i].setOnLongClickListener(v -> {               // per-LED long-press handler
                LED_EDIT_CustomRGB[_R].setText(
                        String.valueOf(LED_Color[z][_R]));               // copy red into the field
                LED_EDIT_CustomRGB[_G].setText(
                        String.valueOf(LED_Color[z][_G]));               // copy green into the field
                LED_EDIT_CustomRGB[_B].setText(
                        String.valueOf(LED_Color[z][_B]));               // copy blue into the field
                Main._Toast("{ " + LED_Color[z][_R] + " "
                        + LED_Color[z][_G] + " " + LED_Color[z][_B] + " }"); // confirm to the user
                return true;                                             // consume the long-press
            });
        }
    }

    // --------------------------------------------------------
    // Brightness SeekBar
    // --------------------------------------------------------
    /**
     * Configure the brightness BubbleSeekBar and attach listeners.
     * On release → sends brightness via DATAs.
     *
     * @returns void — wires the brightness slider and steppers as a side effect.
     */
    private void _setupBrightnessBar() {                            // wires the brightness slider and its steppers
        LED_Brightness.getConfigBuilder()
                .min(0).progress(0).build();                            // configure the slider's initial range/value

        LED_Brightness.setOnProgressChangedListener(
            new BubbleSeekBar.OnProgressChangedListenerAdapter() {      // slider drag/release listener

                /** Live label update while dragging */
                @Override
                public void onProgressChanged(BubbleSeekBar bar,
                                              int progress,
                                              float progressFloat,
                                              boolean fromUser) {         // fires on every drag tick
                    _updateBrightnessLabel(progress);                     // live-update the label only, no send yet
                }

                /** Send brightness when finger is lifted */
                @Override
                public void getProgressOnActionUp(BubbleSeekBar bar,
                                                  int progress,
                                                  float progressFloat) {  // fires once the finger is lifted
                    _commitBrightness(progress);                          // send the final value
                }
            });

        LED_BrightnessStepMinus.setOnClickListener(v -> _stepBrightness(-1)); // wire the decrement stepper
        LED_BrightnessStepPlus .setOnClickListener(v -> _stepBrightness(+1)); // wire the increment stepper
        _updateBrightnessLabel(0);                                      // paint the initial label
    }

    /**
     * Nudges brightness by one step, clamped to [0, LED_MAX_BRIGHTNESS].
     *
     * @param direction +1 or -1.
     * @returns void — nudges and commits brightness as a side effect.
     */
    private void _stepBrightness(int direction) {                   // nudges brightness ±1, clamped to valid range
        int next = LED_Brightness.getProgress() + direction;           // proposed new progress value
        if (next < 0 || next > LED_MAX_BRIGHTNESS) return;             // out of range, ignore
        LED_Brightness.setProgress(next);                               // move the slider
        _commitBrightness(next);                                        // send the new value
    }

    /**
     * Sends brightness over UDP and refreshes label + stepper dim state.
     *
     * @param progress Brightness value to commit and send.
     * @returns void — sends the brightness command and refreshes the UI as a side effect.
     */
    private void _commitBrightness(int progress) {                  // sends brightness and refreshes the label/steppers
        DATAs.sendSelectLed(LED_Selected, LED_TOTAL);                  // send selection first
        DATAs.sendBrightness(progress);                                 // send the brightness command
        Main._Console(false, "►►",
                "BR PROGRESS {{#Y}" + progress + "{##}}");             // log the sent value
        _updateBrightnessLabel(progress);                               // refresh the label
    }

    /**
     * Refreshes the BRIGHTNESS label and dims steppers at edges.
     *
     * @param progress Current brightness value.
     * @returns void — refreshes the brightness label and stepper enabled state as a side effect.
     */
    @RequiresApi(api = Build.VERSION_CODES.M)
    private void _updateBrightnessLabel(int progress) {             // refreshes the brightness label and stepper dim state
        String prefix   = "BRIGHTNESS";                                // section label text
        String fullText = prefix;                                       // no suffix text currently appended
        SpannableStringBuilder sb = new SpannableStringBuilder(fullText); // spannable builder for the tinted label
        ForegroundColorSpan cs = new ForegroundColorSpan(
                Main.getResources().getColor(
                        R.color.skbar_section_text_color, null));       // section-text color span
        sb.setSpan(cs, prefix.length(), fullText.length(),
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);                    // apply the span (currently a no-op range)
        LED_BrightnessText.setText(sb);                                 // apply the spanned label
        LED_BrightnessValue.setText(String.valueOf(progress));         // update the numeric value display

        boolean canDec = progress > 0;                                  // can still decrement
        boolean canInc = progress < LED_MAX_BRIGHTNESS;                 // can still increment
        LED_BrightnessStepMinus.setEnabled(canDec);                     // enable/disable the decrement stepper
        LED_BrightnessStepPlus .setEnabled(canInc);                     // enable/disable the increment stepper
        LED_BrightnessStepMinus.setAlpha(canDec ? 1f : 0.3f);           // dim the decrement stepper at the floor
        LED_BrightnessStepPlus .setAlpha(canInc ? 1f : 0.3f);           // dim the increment stepper at the ceiling
    }

    // ========================================================
    //  Dual-colour management
    // ========================================================

    /**
     * Load the saved dual-colour list from SharedPreferences.
     * Key namespace: "FuZz_DualColor" – integer keys "0", "1", …
     *
     * @returns void — loads the saved dual-color list as a side effect.
     */
    private void _dualColorLoad() {                                 // loads the saved dual-color list from SharedPreferences
        SharedPreferences sp = Main.getSharedPreferences(
                "FuZz_DualColor", Context.MODE_PRIVATE);                // open the dual-color prefs
        LED_DualColorList.clear();                                      // start from an empty list
        int size = sp.getAll().size();                                  // total saved entries
        for (int i = 0; i < size; i++) {                                 // walk each integer-keyed entry
            LED_DualColorList.add(i, sp.getString(String.valueOf(i), null)); // load this entry into the list
        }
    }

    /**
     * Persist the current dual-colour list to SharedPreferences.
     * Called after every add or delete.
     *
     * @returns void — persists the dual-color list as a side effect.
     */
    private void _dualColorSave() {                                 // persists the current dual-color list
        SharedPreferences.Editor ed = Main.getSharedPreferences(
                "FuZz_DualColor", Context.MODE_PRIVATE).edit().clear(); // clear the old saved set first
        for (int i = 0; i < LED_DualColorList.size(); i++) {            // walk every current entry
            ed.putString(String.valueOf(i), LED_DualColorList.get(i)); // write it back under its integer key
        }
        ed.commit();                                                    // commit synchronously
    }

    /**
     * Rebuild the Dual Color popup's two sections from LED_DualColorList:
     *   - RANDOM (index 0), injected into dualColorRandomSlot - one big
     *     venn-mode button, always on top since it's the primary action.
     *   - SAVED pairs (index 1..N), injected into dualColorPopupContainer
     *     as a grid of DUAL_BTN_GRID_COLUMNS-per-row, newest first. Shows
     *     a muted placeholder line instead of an empty grid when the list
     *     is empty.
     *
     * No-op while the Dual Color popup is closed (either container == null)
     * - there's nothing to render into. showDualColorPopup() calls this
     * again right after inflating, so both sections are always fresh the
     * moment the popup opens; add/delete calls it too, but only have a
     * visible effect while the popup is open (harmless otherwise).
     *
     * @returns void — rebuilds the popup's RANDOM + SAVED sections as a side effect.
     */
    private void _dualColorCreate() {                               // rebuilds the popup's RANDOM + SAVED sections
        if (dualColorPopupContainer == null || dualColorRandomSlot == null) return; // popup isn't open - nothing to render into

        float dp = Main.getResources().getDisplayMetrics().density; // dp-to-px scale factor
        int strokeColor = ThemeManager.getColor(Main, R.color.stroke_line_color); // themed swatch border color

        // ---- RANDOM (index 0) --------------------------------------------
        dualColorRandomSlot.removeAllViews();                          // clear any previous RANDOM button

        int randSizePx = (int) (DUAL_BTN_RANDOM_SIZE_DP * dp);         // RANDOM swatch diameter, px
        Button randBtn = new Button(Main);                              // the RANDOM swatch button
        randBtn.setId(0);                                                // id 0 marks it as the random slot
        LED_BTN_DualColor[0] = randBtn;                                 // store the reference

        DualColorDrawable randDr = new DualColorDrawable(DUAL_BTN_SPLIT_ANGLE_DEG); // its live-tintable background
        randDr.setStroke(2.5f * dp, strokeColor);                       // themed border
        // Venn pair, not a split circle - the only non-solid button in the
        // popup, so it reads as "two colours, randomized" with no label needed.
        randDr.setVennMode(true);                                       // render as an overlapping venn pair
        randBtn.setBackground(randDr);                                  // apply the background
        reloadRandDualColor();                                          // roll + apply the current random pair

        FrameLayout.LayoutParams randParams = new FrameLayout.LayoutParams(randSizePx, randSizePx); // fixed square size
        dualColorRandomSlot.addView(randBtn, randParams);               // add the button into its slot

        // Long-click: hand-dial the random pair on the colour wheel.
        randBtn.setOnLongClickListener(v -> {                          // long-press opens the hand-dial color wheel
            _openRandColorWheel(randBtn, randDr);                       // open it
            return true;                                                 // consume the long-press
        });
        // Click: send the current random pair, then smoothly morph the
        // swatch to a freshly-rolled one (see _smoothRerollRandDualColor())
        // instead of reloadRandDualColor()'s instant snap.
        randBtn.setOnClickListener(v -> {                              // tap sends the current random pair
            if (STS.isAmbilightOn()) {                                   // guarded while Ambilight is capturing
                Main._Toast("{ AMBILIGHT ON }");                         // tell the user why nothing happened
                return;                                                  // stop here
            }
            int[] rgbL = _hexToRgb(LED_RandDualColor.substring(0, 6));  // decode the left color
            int[] rgbR = _hexToRgb(LED_RandDualColor.substring(6, 12)); // decode the right color
            DATAs.sendDualColor(rgbL[_R], rgbL[_G], rgbL[_B], rgbR[_R], rgbR[_G], rgbR[_B]); // send the pair
            Main._Toast("[RANDOM DUAL COLOR]");                        // confirm to the user
            _smoothRerollRandDualColor(randDr);                        // smoothly morph to a fresh pair
            _deselectAll();                                             // clear the LED selection
        });

        // ---- SAVED pairs (index 1..N): 3-per-row grid, newest first ------
        LinearLayout rowsHost = dualColorPopupContainer;                // the saved-pairs grid container
        rowsHost.removeAllViews();                                      // clear any previous grid

        int listSize = LED_DualColorList.size();                       // number of saved pairs

        if (listSize == 0) {                                            // nothing saved yet
            TextView empty = new TextView(Main);                         // placeholder label
            empty.setText("No saved pairs yet - long-press RANDOM to hand-dial one."); // hint text
            empty.setTextColor(ThemeManager.getColor(Main, R.color.text_muted_grey)); // muted color
            empty.setTextSize(10);                                        // small text
            empty.setAlpha(0.8f);                                         // slightly faded
            empty.setGravity(Gravity.CENTER);                             // centered text
            empty.setPadding(0, (int) (4 * dp), 0, (int) (10 * dp));      // vertical padding
            rowsHost.addView(empty);                                      // add the placeholder
            return;                                                      // nothing more to build
        }

        int sizePx   = (int) (DUAL_BTN_SIZE_DP * dp);                   // saved-pair swatch diameter, px
        int rowGapPx = (int) (8 * dp);                                  // gap between grid rows, px
        int cols     = DUAL_BTN_GRID_COLUMNS;                           // columns per row

        LinearLayout currentRow = null;                                 // the row currently being filled

        for (int i = 1; i <= listSize; i++) {                            // walk display positions 1..listSize
            final int i_ = i;                                            // captured display position for the lambda
            // REVERSE index: newest colour appears first in the grid
            final int listIndex = listSize - i;                          // actual list index, newest-first order

            if ((i - 1) % cols == 0) {                                   // start of a new row
                currentRow = new LinearLayout(Main);                      // fresh row container
                currentRow.setOrientation(LinearLayout.HORIZONTAL);      // swatches laid out side by side
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); // full-width row
                if (i > 1) rowParams.topMargin = rowGapPx;                // gap above every row but the first
                rowsHost.addView(currentRow, rowParams);                  // add the row to the grid
            }

            // Equal-width cell so the row reads as a real 3-column grid at
            // any dialog width, with the fixed-size circular swatch
            // centred inside it (a 0dp/weight=1 Button would stretch the
            // DualColorDrawable into an oval instead of a circle).
            FrameLayout cell = new FrameLayout(Main);                    // equal-width cell for this swatch
            LinearLayout.LayoutParams cellParams = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);         // weighted equal-width cell
            currentRow.addView(cell, cellParams);                        // add the cell to the current row

            Button btn = new Button(Main);                                // this saved pair's swatch button
            btn.setId(i);                                                 // id matches its display position
            LED_BTN_DualColor[i] = btn;                                  // store the reference

            DualColorDrawable dr = new DualColorDrawable(DUAL_BTN_SPLIT_ANGLE_DEG); // its live-tintable background
            dr.setStroke(2 * dp, strokeColor);                           // themed border
            String[] pair = LED_DualColorList.get(listIndex).split("\\."); // split "RRGGBB.RRGGBB" into its two halves
            int c1 = Color.parseColor("#" + pair[0]);                    // parse the left color
            int c2 = Color.parseColor("#" + pair[1]);                    // parse the right color
            dr.setColors(c1, c2);                                        // apply the split colors
            btn.setBackground(dr);                                       // apply the background

            FrameLayout.LayoutParams btnParams = new FrameLayout.LayoutParams(sizePx, sizePx); // fixed square size
            btnParams.gravity = Gravity.CENTER;                          // centered within its cell
            cell.addView(btn, btnParams);                                // add the button into its cell

            // Long-click: delete this saved entry.
            btn.setOnLongClickListener(v -> {                           // long-press deletes this saved pair
                LED_DualColorList.remove(listIndex);                      // remove it from the list
                Main._Toast("[DELETED]");                                 // confirm to the user
                _dualColorSave();                                         // persist the updated list
                _dualColorCreate();                                       // rebuild the grid
                return true;                                              // consume the long-press
            });

            // Click: apply this saved pair via UDP.
            btn.setOnClickListener(v -> {                               // tap sends this saved pair
                if (STS.isAmbilightOn()) {                                 // guarded while Ambilight is capturing
                    Main._Toast("{ AMBILIGHT ON }");                       // tell the user why nothing happened
                    return;                                                // stop here
                }
                String[] sp2 = LED_DualColorList.get(listIndex).split("\\."); // re-split the saved pair
                DATAs.sendDualColor(
                    Integer.parseInt(sp2[0].substring(0, 2), 16),
                    Integer.parseInt(sp2[0].substring(2, 4), 16),
                    Integer.parseInt(sp2[0].substring(4, 6), 16),
                    Integer.parseInt(sp2[1].substring(0, 2), 16),
                    Integer.parseInt(sp2[1].substring(2, 4), 16),
                    Integer.parseInt(sp2[1].substring(4, 6), 16));        // decode and send both halves
                Main._Toast("[DUAL COLOR " + i_ + "]");                  // confirm to the user
                _deselectAll();                                          // clear the LED selection
            });
        }

        // Pad a partial last row with empty weighted cells so its swatches
        // stay left-aligned at the same column width as full rows, instead
        // of stretching to fill the leftover space.
        if (currentRow != null) {                                       // at least one row was built
            int remainder = listSize % cols;                             // how many cells the last row is short
            if (remainder != 0) {                                        // last row is partial
                for (int pad = 0; pad < cols - remainder; pad++) {        // add one spacer per missing column
                    View spacer = new View(Main);                          // invisible spacer view
                    LinearLayout.LayoutParams spacerParams = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f); // same weighted width as a real cell
                    currentRow.addView(spacer, spacerParams);             // add the spacer
                }
            }
        }
    }

    /** Fixed card width (dp) - wide enough for a comfortable 3-column swatch grid, same convention as ParfumPopup.CARD_WIDTH_DP. */
    private static final int DUAL_POPUP_CARD_WIDTH_DP = 300;           // fixed popup card width, dp

    /** Backdrop dim amount behind the card - matches ParfumPopup/TestModePopup/DiffuserUsagePopup. */
    private static final float DUAL_POPUP_DIM_AMOUNT = 0.45f;          // backdrop dim fraction behind the popup

    /**
     * Show the Dual Color popup - the random-pair spotlight button plus
     * every saved pair, exactly what used to sit inline in the bottom bar
     * (see MainActivity._Init_PageButtons()'s doc comment for why that row
     * moved here). Built entirely in Java, no XML layout file - same
     * "accent header bar on a rounded card" language as ParfumPopup /
     * TestModePopup / DiffuserUsagePopup, so it finally looks like it
     * belongs with the rest of the app instead of the old plain
     * dots+strip AlertDialog it used to be.
     *
     * Called by: MainActivity, the "DUAL COLOR" button's click listener.
     * @returns void — builds and shows the Dual Color popup as a side effect.
     */
    public void showDualColorPopup() {                              // builds and shows the Dual Color popup
        // Guards against WindowManager.BadTokenException if the activity
        // finished before this ran - see ColorWheelPopup.show() for the
        // full explanation.
        if (Main.isFinishing() || Main.isDestroyed()) return;          // activity is going away - don't show anything

        float dp = Main.getResources().getDisplayMetrics().density;    // dp-to-px scale factor
        int accentBg  = ThemeManager.getColor(Main, R.color.tab_active_tint); // header accent fill
        int titleCol  = ThemeManager.getColor(Main, R.color.skbar_settings_title); // title/accent text color
        int cardBgCol = ThemeManager.getColor(Main, R.color.skbar_whole_settings); // card body fill
        int strokeCol = ThemeManager.getColor(Main, R.color.stroke_line_color); // card border color
        int mutedCol  = ThemeManager.getColor(Main, R.color.text_muted_grey); // muted hint text color

        LinearLayout card = new LinearLayout(Main);                    // popup's outer card container
        card.setOrientation(LinearLayout.VERTICAL);                    // header above body

        // ── Accent header bar (rounded top corners matching the card) ──
        TextView header = new TextView(Main);                          // popup header label
        header.setText("DUAL COLOR");                                  // header text
        header.setAllCaps(true);                                        // uppercase styling
        header.setLetterSpacing(0.14f);                                 // wide letter spacing
        header.setTypeface(null, Typeface.BOLD);                        // bold weight
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);             // header text size
        header.setTextColor(titleCol);                                  // themed title color
        header.setGravity(Gravity.CENTER);                              // centered text
        header.setPadding(0, (int) (12 * dp), 0, (int) (12 * dp));      // vertical padding
        GradientDrawable headerBg = new GradientDrawable();             // header background
        headerBg.setColor(accentBg);                                    // accent fill
        float cardRadius = 16 * dp;                                     // shared card corner radius
        headerBg.setCornerRadii(new float[]{cardRadius, cardRadius, cardRadius, cardRadius, 0, 0, 0, 0}); // rounded top corners only
        header.setBackground(headerBg);                                 // apply the header background
        card.addView(header);                                           // add the header to the card

        // ── Body ─────────────────────────────────────────────
        LinearLayout body = new LinearLayout(Main);                    // popup body container
        body.setOrientation(LinearLayout.VERTICAL);                    // stack sections vertically
        body.setPadding((int) (14 * dp), (int) (14 * dp), (int) (14 * dp), (int) (10 * dp)); // body padding

        // RANDOM spotlight: two flat, static glow rings (no real blur -
        // minSdk 21 predates RenderEffect) behind the live venn button,
        // fading outward from the theme accent.
        LinearLayout randomSection = new LinearLayout(Main);           // RANDOM section container
        randomSection.setOrientation(LinearLayout.VERTICAL);           // glow + label stacked vertically
        randomSection.setGravity(Gravity.CENTER_HORIZONTAL);           // centered horizontally
        randomSection.setPadding(0, 0, 0, (int) (8 * dp));              // bottom padding before the divider

        int glowOuterPx = (int) (98 * dp);                              // outer glow ring diameter, px
        int glowInnerPx = (int) (84 * dp);                              // inner glow ring diameter, px
        int randomBtnPx = (int) (DUAL_BTN_RANDOM_SIZE_DP * dp);         // RANDOM button diameter, px

        FrameLayout glowSlot = new FrameLayout(Main);                  // glow-ring stack container
        glowSlot.setLayoutParams(new LinearLayout.LayoutParams(glowOuterPx, glowOuterPx)); // sized to the outer ring

        View ringOuter = new View(Main);                                // outer glow ring
        GradientDrawable ringOuterBg = new GradientDrawable();          // outer ring background
        ringOuterBg.setShape(GradientDrawable.OVAL);                    // circular shape
        ringOuterBg.setColor(_withAlpha(titleCol, 0.10f));              // faint accent tint
        ringOuter.setBackground(ringOuterBg);                           // apply the background
        FrameLayout.LayoutParams ringOuterLp = new FrameLayout.LayoutParams(glowOuterPx, glowOuterPx); // outer ring size
        ringOuterLp.gravity = Gravity.CENTER;                           // centered in the slot
        glowSlot.addView(ringOuter, ringOuterLp);                       // add the outer ring

        View ringInner = new View(Main);                                // inner glow ring
        GradientDrawable ringInnerBg = new GradientDrawable();          // inner ring background
        ringInnerBg.setShape(GradientDrawable.OVAL);                    // circular shape
        ringInnerBg.setColor(_withAlpha(titleCol, 0.18f));              // slightly stronger accent tint
        ringInner.setBackground(ringInnerBg);                           // apply the background
        FrameLayout.LayoutParams ringInnerLp = new FrameLayout.LayoutParams(glowInnerPx, glowInnerPx); // inner ring size
        ringInnerLp.gravity = Gravity.CENTER;                           // centered in the slot
        glowSlot.addView(ringInner, ringInnerLp);                       // add the inner ring

        dualColorRandomSlot = new FrameLayout(Main); // the live button (built in _dualColorCreate()) lands in here
        FrameLayout.LayoutParams randomSlotLp = new FrameLayout.LayoutParams(randomBtnPx, randomBtnPx); // RANDOM button slot size
        randomSlotLp.gravity = Gravity.CENTER;                          // centered in the glow stack
        glowSlot.addView(dualColorRandomSlot, randomSlotLp);            // add the slot the RANDOM button will populate

        randomSection.addView(glowSlot);                                // add the glow stack to the section

        TextView randomLabel = new TextView(Main);                     // "RANDOM" caption label
        randomLabel.setText("RANDOM");                                  // label text
        randomLabel.setAllCaps(true);                                   // uppercase styling
        randomLabel.setLetterSpacing(0.12f);                            // wide letter spacing
        randomLabel.setTypeface(null, Typeface.BOLD);                   // bold weight
        randomLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);         // small caption size
        randomLabel.setTextColor(titleCol);                             // themed title color
        randomLabel.setPadding(0, (int) (8 * dp), 0, 0);                // top padding below the glow stack
        randomSection.addView(randomLabel);                             // add the label

        TextView randomHint = new TextView(Main);                      // usage hint label
        randomHint.setText("tap to send · long-press to hand-dial");   // hint text
        randomHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8);          // very small hint size
        randomHint.setTextColor(mutedCol);                              // muted color
        randomHint.setAlpha(0.8f);                                      // slightly faded
        randomHint.setPadding(0, (int) (3 * dp), 0, 0);                 // small top padding
        randomSection.addView(randomHint);                              // add the hint

        body.addView(randomSection);                                    // add the RANDOM section to the body

        View divider = new View(Main);                                  // thin divider between RANDOM and SAVED sections
        divider.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (1 * dp))); // full-width, 1dp tall
        divider.setBackgroundColor(strokeCol);                          // themed divider color
        body.addView(divider);                                          // add the divider

        TextView savedCaption = new TextView(Main);                    // "SAVED PAIRS" section caption
        savedCaption.setText("SAVED PAIRS");                            // caption text
        savedCaption.setAllCaps(true);                                  // uppercase styling
        savedCaption.setLetterSpacing(0.12f);                           // wide letter spacing
        savedCaption.setTypeface(null, Typeface.BOLD);                  // bold weight
        savedCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);        // small caption size
        savedCaption.setTextColor(titleCol);                            // themed title color
        savedCaption.setAlpha(0.75f);                                   // slightly faded
        savedCaption.setPadding((int) (2 * dp), (int) (10 * dp), 0, (int) (6 * dp)); // caption padding
        body.addView(savedCaption);                                     // add the caption

        ScrollView scroll = new ScrollView(Main);                      // scrollable wrapper for a long saved-pairs grid
        dualColorPopupContainer = new LinearLayout(Main);               // the saved-pairs grid container
        dualColorPopupContainer.setOrientation(LinearLayout.VERTICAL); // rows stacked vertically
        scroll.addView(dualColorPopupContainer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)); // fill the scroll view
        body.addView(scroll);                                           // add the scrollable grid to the body

        card.addView(body);                                             // add the body to the card

        // ── Card frame ───────────────────────────────────────
        GradientDrawable cardBg = new GradientDrawable();               // the card's own background
        cardBg.setColor(cardBgCol);                                     // themed fill
        cardBg.setCornerRadius(cardRadius);                             // rounded corners (all four, unlike the header)
        cardBg.setStroke((int) (1 * dp), strokeCol);                    // themed border
        card.setBackground(cardBg);                                     // apply the background
        card.setClipToOutline(true);                                   // clip children to the rounded corners

        _dualColorCreate();   // populate immediately - both containers are non-null now

        int widthPx = (int) (DUAL_POPUP_CARD_WIDTH_DP * dp);            // fixed popup width, px
        dualColorPopup = new PopupWindow(card, widthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true); // build the popup window
        dualColorPopup.setOutsideTouchable(true);                       // dismiss on outside tap
        dualColorPopup.setFocusable(true);                              // required for outside-touch dismissal to work
        dualColorPopup.setBackgroundDrawable(new ColorDrawable(0));    // transparent window background (card supplies its own)
        dualColorPopup.setElevation(16 * dp);                           // drop shadow elevation
        try {
            dualColorPopup.showAtLocation(Main.findViewById(android.R.id.content), Gravity.CENTER, 0, 0); // show centered on screen
        } catch (WindowManager.BadTokenException e) {                   // activity finished in the meantime
            dualColorPopup = null;                                       // drop the reference
            return; // activity finished in the gap between the check above and here
        }
        dualColorPopup.setOnDismissListener(() -> {                    // cleanup once the popup closes
            dualColorPopupContainer = null;                              // drop the grid container reference
            dualColorRandomSlot = null;                                  // drop the RANDOM slot reference
            dualColorPopup = null;                                       // drop the popup reference
        });

        _dualColorDimBehind(dualColorPopup);                            // dim the window behind the card
        _dualColorAnimateIn(card);                                      // play the entrance animation
    }

    /**
     * Returns a color with its alpha channel replaced (0-1 fraction), same
     * trick used for the RANDOM button's static glow rings.
     *
     * @param color         Base color (alpha ignored).
     * @param alphaFraction New alpha as a 0-1 fraction.
     * @returns color with its alpha channel replaced (0-1 fraction).
     */
    private int _withAlpha(int color, float alphaFraction) {       // returns a color with its alpha channel replaced
        int alpha = Math.round(255 * alphaFraction);                    // convert the fraction to a 0-255 alpha value
        return (color & 0x00FFFFFF) | (alpha << 24);                   // combine the RGB bits with the new alpha
    }

    /**
     * Dims the window behind the popup card (dialog-style backdrop), same
     * helper every other popup class in this app duplicates locally.
     *
     * @param p The popup window to dim behind.
     * @returns void — applies the dim-behind window flag as a side effect.
     */
    private void _dualColorDimBehind(PopupWindow p) {                // dims the window behind the popup card
        View root = p.getContentView().getRootView();                  // the popup's root view
        WindowManager wm = (WindowManager) Main.getSystemService(Context.WINDOW_SERVICE); // window manager service
        if (wm == null || !(root.getLayoutParams() instanceof WindowManager.LayoutParams)) return; // can't dim without real window params
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) root.getLayoutParams(); // the popup's window params
        lp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;        // enable the dim-behind flag
        lp.dimAmount = DUAL_POPUP_DIM_AMOUNT;                           // set the dim fraction
        wm.updateViewLayout(root, lp);                                  // apply the updated params
    }

    /**
     * Dialog-style entrance: quick scale-up + fade-in of the card.
     *
     * @param card The popup card view to animate in.
     * @returns void — plays the entrance animation as a side effect.
     */
    private void _dualColorAnimateIn(View card) {                   // plays the popup card's entrance animation
        card.setScaleX(0.88f);                                         // start slightly shrunk
        card.setScaleY(0.88f);                                         // start slightly shrunk
        card.setAlpha(0f);                                              // start fully transparent
        card.animate()
            .scaleX(1f).scaleY(1f).alpha(1f)                            // animate to full size + opacity
            .setDuration(160)                                           // quick entrance
            .setInterpolator(new DecelerateInterpolator())              // ease-out curve
            .start();                                                   // play it
    }

    /**
     * Generate a new pair of high-contrast random colours for the random
     * dual-colour button. Stores the result in LED_RandDualColor - ALWAYS,
     * regardless of whether the popup's button[0] currently exists (the
     * shake gesture and getRandDualColorHex() need a valid value even if the
     * Dual Color popup has never been opened this session) - and additionally
     * updates button[0]'s live gradient when it does exist.
     *
     * Algorithm:
     *   1. Pick a random HSV hue (0-360)
     *   2. Second hue = first + 120-180° (complementary/triadic)
     *   3. Both colours use high saturation (0.85) and brightness (0.90)
     *
     * @returns void — rolls and stores a fresh random dual-color pair as a side effect.
     */
    public void reloadRandDualColor() {                             // rolls a fresh random dual-color pair
        Random rnd   = new Random();                                    // random source
        float  hue1  = rnd.nextFloat() * 360f;                         // random base hue, 0-360
        float  offset = 120f + (rnd.nextFloat() * 60f);                // complementary offset, 120-180 degrees
        float  hue2  = (hue1 + offset) % 360f;                         // second hue, wrapped into 0-360

        int c1 = Color.HSVToColor(new float[]{hue1, 0.85f, 0.9f});     // first color, high saturation + brightness
        int c2 = Color.HSVToColor(new float[]{hue2, 0.85f, 0.9f});     // second color, high saturation + brightness

        LED_RandDualColor = String.format("%06X%06X",
                c1 & 0xFFFFFF, c2 & 0xFFFFFF);                          // store as a 12-char hex string

        if (LED_BTN_DualColor[0] != null) {                            // popup's RANDOM button currently exists
            DualColorDrawable dr = (DualColorDrawable)
                    LED_BTN_DualColor[0].getBackground();                // its live-tintable background
            dr.setColors(c1, c2);                                       // apply the new colors immediately
        }
    }

    /**
     * Opens the hand-dial colour wheel for the random button, positioned
     * above the dual-colour button bar. While open: dragging a marker or
     * hitting SPIN updates the button LIVE (via dr.setColors, same drawable
     * instance the button is already showing). Closing the popup - whether
     * by tapping outside or hitting SET - commits the final pair to
     * LED_RandDualColor and sends it over UDP exactly like a normal tap
     * would. Unlike a normal tap, it does NOT reroll afterward - a manual
     * pick is a deliberate choice, so it stays showing on the button
     * (and stays what the NEXT plain tap would resend) until the user
     * taps for a fresh random one themselves. Previously this rerolled
     * immediately, silently discarding whatever colour you'd just hand-
     * dialled the moment you set it - fixed.
     *
     * @param anchor The RANDOM button, used as the wheel's anchor view.
     * @param dr     The RANDOM button's live drawable, for live preview updates.
     * @returns void — opens the hand-dial color wheel as a side effect.
     */
    private void _openRandColorWheel(Button anchor, DualColorDrawable dr) { // opens the hand-dial color wheel for the RANDOM button
        int[] rgbL = _hexToRgb(LED_RandDualColor.substring(0, 6));     // decode the current left color
        int[] rgbR = _hexToRgb(LED_RandDualColor.substring(6, 12));    // decode the current right color
        int c1 = Color.rgb(rgbL[_R], rgbL[_G], rgbL[_B]);              // pack the left color
        int c2 = Color.rgb(rgbR[_R], rgbR[_G], rgbR[_B]);              // pack the right color

        new ColorWheelPopup(Main).show(anchor, c1, c2,
                (liveC1, liveC2) -> dr.setColors(liveC1, liveC2),       // live preview while dragging
                (finalC1, finalC2) -> {                                  // committed on SET/dismiss
                    if (STS.isAmbilightOn()) {                            // guarded while Ambilight is capturing
                        Main._Toast("{ AMBILIGHT ON }");                  // tell the user why nothing happened
                        return;                                          // stop here
                    }
                    LED_RandDualColor = String.format("%06X%06X",
                            finalC1 & 0xFFFFFF, finalC2 & 0xFFFFFF);      // store the committed pair
                    int[] L = _hexToRgb(LED_RandDualColor.substring(0, 6)); // decode the left color
                    int[] R = _hexToRgb(LED_RandDualColor.substring(6, 12)); // decode the right color
                    DATAs.sendDualColor(L[_R], L[_G], L[_B], R[_R], R[_G], R[_B]); // send it
                    Main._Toast("[RANDOM DUAL COLOR]");                  // confirm to the user
                    _deselectAll();                                      // clear the LED selection
                });
    }

    /** Duration (ms) for the popup's RANDOM swatch to smoothly morph to a freshly-rolled pair after a tap-to-send. */
    private static final int DUAL_RANDOM_REROLL_MS = 550;              // reroll morph duration, ms

    /**
     * Smoothly cross-fades the popup's RANDOM swatch from whatever it's
     * currently showing to a freshly-rolled pair, instead of
     * reloadRandDualColor()'s instant snap. One-shot (not a loop, unlike
     * BTN_DualColorOpen's endless drift on the footer) - this only ever
     * changes in response to a tap. Same HSV recipe as reloadRandDualColor()
     * (high saturation/brightness, 120-180 degree complementary offset).
     *
     * Called by: the popup RANDOM button's click handler only - hand-
     * dialling (_openRandColorWheel) deliberately does NOT reroll after
     * SET, so it never calls this.
     *
     * @param dr  The random swatch's live drawable (LED_BTN_DualColor[0]'s background).
     * @returns void — morphs the RANDOM swatch to a fresh pair as a side effect.
     */
    private void _smoothRerollRandDualColor(DualColorDrawable dr) { // morphs the RANDOM swatch to a fresh random pair
        int[] fromRgbL = _hexToRgb(LED_RandDualColor.substring(0, 6));  // decode the current left color
        int[] fromRgbR = _hexToRgb(LED_RandDualColor.substring(6, 12)); // decode the current right color
        int fromC1 = Color.rgb(fromRgbL[_R], fromRgbL[_G], fromRgbL[_B]); // pack the starting left color
        int fromC2 = Color.rgb(fromRgbR[_R], fromRgbR[_G], fromRgbR[_B]); // pack the starting right color

        Random rnd    = new Random();                                   // random source
        float  hue1   = rnd.nextFloat() * 360f;                        // random base hue, 0-360
        float  offset = 120f + (rnd.nextFloat() * 60f);                // complementary offset, 120-180 degrees
        float  hue2   = (hue1 + offset) % 360f;                        // second hue, wrapped into 0-360
        int toC1 = Color.HSVToColor(new float[]{hue1, 0.85f, 0.9f});   // target left color
        int toC2 = Color.HSVToColor(new float[]{hue2, 0.85f, 0.9f});   // target right color

        LED_RandDualColor = String.format("%06X%06X", toC1 & 0xFFFFFF, toC2 & 0xFFFFFF); // store the new pair immediately

        ArgbEvaluator eval = new ArgbEvaluator();                       // ARGB interpolator
        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);             // drives the 0..1 morph progress
        anim.setDuration(DUAL_RANDOM_REROLL_MS);                        // morph duration
        anim.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator()); // smooth ease-in/ease-out
        anim.addUpdateListener(a -> {                                   // per-frame update callback
            float f = (float) a.getAnimatedValue();                     // current morph progress, 0..1
            int c1 = (int) eval.evaluate(f, fromC1, toC1);              // interpolated left color
            int c2 = (int) eval.evaluate(f, fromC2, toC2);              // interpolated right color
            dr.setColors(c1, c2);                                       // apply the interpolated colors
        });
        anim.start();                                                   // start the morph
    }

    /**
     * Called by DATAr when a dual-color packet arrives from the Arduino.
     * Appends the received pair to the list, saves, and rebuilds the UI.
     *
     * @param r1  Left  Red   0-255
     * @param g1  Left  Green 0-255
     * @param b1  Left  Blue  0-255
     * @param r2  Right Red   0-255
     * @param g2  Right Green 0-255
     * @param b2  Right Blue  0-255
     * @returns void — appends the pair to the saved list as a side effect.
     */
    public void addDualColor(int r1, int g1, int b1, int r2, int g2, int b2) { // appends a received dual-color pair to the saved list
        String left  = String.format("%02x%02x%02x", r1, g1, b1);      // format the left half as hex
        String right = String.format("%02x%02x%02x", r2, g2, b2);      // format the right half as hex
        Log.d(TAG, "addDualColor(" + left + "." + right + ")");        // log the addition
        LED_DualColorList.add(left + "." + right);                     // append the combined entry
        _dualColorSave();                                                // persist the updated list
        _dualColorCreate();                                              // rebuild the popup grid
    }

    // ========================================================
    //  LED selection helpers
    // ========================================================

    /**
     * Toggle selection state of a single LED.
     * Updates both LED_Selected[] and the button label ("•" / "").
     *
     * @param led  LED index 0 … LED_TOTAL-1
     * @returns void — toggles the LED's selection state as a side effect.
     */
    private void _selectToggle(int led) {                           // toggles a single LED's selection state
        LED_Selected[led] = !LED_Selected[led];                        // flip the selection flag

        // HB LED is now a HeartbeatPatternView, not a Button - skip setText
        if (led != LED_HB) {                                            // real button, not the HB slot
            LED_BTN_Leds[led].setText(LED_Selected[led] ? "•" : "");   // update the button's selection glyph
        }

        if (LED_Selected[led]) _startSelectStroke(led);                // start the breathing pulse if now selected
        else                   _stopSelectStroke(led);                 // stop it if now deselected
    }

    /**
     * Select ALL LEDs.
     * Sets every LED_Selected[i] = true and marks button with "•".
     *
     * @returns void — selects every LED as a side effect.
     */
    private void _selectAll() {                                    // selects every LED
        for (int i = 0; i < LED_TOTAL; i++) {                          // walk every LED
            LED_Selected[i] = true;                                     // mark as selected
            // HB LED is now a HeartbeatPatternView, not a Button - skip setText
            if (i != LED_HB) {                                          // real button, not the HB slot
                LED_BTN_Leds[i].setText("•");                           // update the button's selection glyph
            }
            _startSelectStroke(i);                                      // start the breathing pulse for this LED
        }
    }

    /**
     * Deselect ALL LEDs.
     * Sets every LED_Selected[i] = false and clears button text.
     * Called by Main, STS, and internally.
     *
     * @returns void — deselects every LED as a side effect.
     */
    public void _deselectAll() {                                   // deselects every LED
        for (int i = 0; i < LED_TOTAL; i++) {                          // walk every LED
            LED_Selected[i] = false;                                    // mark as deselected
            // HB LED is now a HeartbeatPatternView, not a Button - skip setText
            if (LED_BTN_Leds[i] != null) {                              // button exists (not the HB slot)
                LED_BTN_Leds[i].setText("");                            // clear the selection glyph
            }
            _stopSelectStroke(i);                                       // stop the breathing pulse for this LED
        }
    }

    // --------------------------------------------------------
    // Selected-LED stroke effect (synchronised breathing pulse)
    // --------------------------------------------------------
    /**
     * Marks a LED button as following the shared breathing-pulse stroke
     * and (re)starts the shared animator if it isn't already running.
     * Colour is fixed (theme accent) - only alpha breathes, width never
     * changes - so newly-added buttons immediately match the in-flight
     * phase of every other selected button instead of starting their own.
     *
     * @param led  LED index 0 … LED_TOTAL-1
     * @returns void — adds the LED to the shared pulse and (re)starts it as a side effect.
     */
    private void _startSelectStroke(int led) {                     // adds a LED to the shared breathing-pulse stroke
        if (LED_BTN_Leds[led] == null && led != LED_HB) return;        // no button to animate (and not the HB slot)
        LED_SelectPulseSet.add(led);                                    // add this LED to the synced set

        if (LED_SelectPulseAnim == null) {                              // no shared animator running yet
            int strokeColor = ThemeManager.getColor(Main, R.color.skbar_settings_title); // fixed pulse color

            LED_SelectPulseAnim = ValueAnimator.ofInt(SELECT_STROKE_ALPHA_MIN, SELECT_STROKE_ALPHA_MAX); // drives alpha between min/max
            LED_SelectPulseAnim.setDuration(SELECT_STROKE_CYCLE_MS);   // one half-cycle's duration
            LED_SelectPulseAnim.setRepeatCount(ValueAnimator.INFINITE); // loop forever
            LED_SelectPulseAnim.setRepeatMode(ValueAnimator.REVERSE);  // ping-pong between min and max alpha
            LED_SelectPulseAnim.addUpdateListener(a -> {                // per-frame update callback
                int alpha = (int) a.getAnimatedValue();                  // current pulse alpha
                int strokeArgb = Color.argb(alpha,
                        Color.red(strokeColor), Color.green(strokeColor), Color.blue(strokeColor)); // apply alpha to the fixed color
                int strokePx = Math.round(SELECT_STROKE_WIDTH_DP
                        * Main.getResources().getDisplayMetrics().density); // fixed stroke width, px

                // Single pass over the synced set on every frame - all
                // selected buttons read the same alpha, which is what
                // keeps them in phase regardless of when each was selected.
                for (int i : LED_SelectPulseSet) {                       // walk every currently-selected LED
                    if (LED_BTN_Leds[i] != null) {                        // real button exists
                        GradientDrawable dr = (GradientDrawable)
                                LED_BTN_Leds[i].getBackground().mutate(); // its mutable background
                        dr.setStroke(strokePx, strokeArgb);               // apply this frame's pulse stroke
                    }
                    // HB has no button background - feed the same color/alpha/width
                    // straight into its pattern outline so it blinks in identical
                    // phase instead of running a separate animation.
                    if (i == LED_HB && LED_HeartbeatPattern != null) {  // the HB slot is currently in the synced set
                        LED_HeartbeatPattern.setSelectStroke(strokeArgb, strokePx); // feed the same stroke into its custom view
                    }
                }
            });
            LED_SelectPulseAnim.start();                                // start the shared animator
        }

        // Immediately set heartbeat pattern selection if HB LED
        if (led == LED_HB && LED_HeartbeatPattern != null) {           // this call is for the HB slot
            LED_HeartbeatPattern.setSelected(true);                     // mark it selected immediately
        }
    }

    /**
     * Removes a LED button from the shared breathing pulse and restores
     * its normal static outline colour. Stops the shared animator once no
     * button is selected, to avoid animating in the background for nothing.
     *
     * @param led  LED index 0 … LED_TOTAL-1
     * @returns void — removes the LED from the shared pulse and restores its outline as a side effect.
     */
    private void _stopSelectStroke(int led) {                      // removes a LED from the shared breathing-pulse stroke
        LED_SelectPulseSet.remove(led);                                 // remove it from the synced set

        if (LED_SelectPulseSet.isEmpty() && LED_SelectPulseAnim != null) { // no LEDs left selected
            LED_SelectPulseAnim.cancel();                                // stop the shared animator
            LED_SelectPulseAnim = null;                                  // drop the reference, saving CPU while idle
        }

        if (LED_BTN_Leds[led] != null) {                                // real button exists
            int strokePx = Math.round(SELECT_STROKE_WIDTH_DP
                    * Main.getResources().getDisplayMetrics().density); // fixed stroke width, px
            int strokeColor = ThemeManager.getColor(Main, R.color.stroke_line_color); // normal static outline color
            GradientDrawable dr = (GradientDrawable)
                    LED_BTN_Leds[led].getBackground().mutate();          // its mutable background
            dr.setStroke(strokePx, strokeColor);                        // restore the normal static outline
        }

        // Handle heartbeat pattern deselection
        if (led == LED_HB && LED_HeartbeatPattern != null) {           // this call is for the HB slot
            LED_HeartbeatPattern.setSelected(false);                    // mark it deselected
        }
    }

    /**
     * Stop every animation LEDManager owns that repeats indefinitely on its
     * own (Handler.postDelayed()/ValueAnimator.INFINITE) rather than being
     * driven by user interaction. Neither HBFx's Handler loop nor
     * LED_SelectPulseAnim is tied to the Activity lifecycle by itself - a
     * Handler is bound to the Looper, not the Activity, and the pulse
     * animator only stops itself when the LAST LED gets deselected (never,
     * if one is still selected at teardown, which is the common case since
     * at least one LED is selected by default). Without this, either one
     * left running at Activity destroy pins the old Activity in memory
     * through LED -> Main and keeps spending CPU on a destroyed screen.
     *
     * Called by: MainActivity.onDestroy().
     * @returns void — stops every self-repeating animation this class owns as a side effect.
     */
    public void stopAllAnimations() {                               // stops every self-repeating animation this class owns
        if (HBFx != null) HBFx.stop();                                  // stop the HB effect simulator's loop
        if (LED_SelectPulseAnim != null) {                              // shared pulse animator still running
            LED_SelectPulseAnim.cancel();                                // stop it
            LED_SelectPulseAnim = null;                                  // drop the reference
        }
    }

    // ========================================================
    //  Colour update (called by DATAr)
    // ========================================================

    /**
     * Apply a new colour to one or all LED buttons with a smooth
     * 300 ms animated transition.
     *
     * Special cases:
     *   • If led == LED_TOTAL → update ALL LEDs.
     *   • If Ambilight is ON for leds 0..LED_AMBILIGHT-1, skip those.
     *   • If led == LED_HB AND TV is ON AND HB_Dual setting != 0,
     *     the button is rendered as a left/right split (dual colour).
     *
     * @param led  Target LED index, or LED_TOTAL for "all LEDs".
     * @param r    Red   0-255
     * @param g    Green 0-255
     * @param b    Blue  0-255
     * @returns void — applies the color(s) with an animated crossfade as a side effect.
     */
    public void updateColor(int led, int r, int g, int b) {        // applies a color to one or all LEDs with an animated crossfade
        Log.v(TAG, "updateColor(led=" + led + " rgb=" + r + "," + g + "," + b + ")"); // verbose log of the request
        for (int i = 0; i < LED_TOTAL; i++) {                          // walk every logical LED
            if (led != LED_TOTAL && i != led) continue;                 // not targeted by this call, skip
            // Stream owns the Ambilight LEDs, and HB is mirrored from COM/BED/LAMP
            // (_updateHBFromAmbientZones) and must never be clobbered back to
            // whatever raw value the firmware reports for the disabled HB effect.
            if (STS.isAmbilightOn() && (i < LED_AMBILIGHT || i == LED_HB)) continue; // Ambilight owns these LEDs right now

            // HB LED is now a HeartbeatPatternView, not a Button - skip button animation.
            // Mirrors the right half too (single-colour assumption), same
            // reasoning as _setColorNow()'s matching branch.
            if (i == LED_HB) {                                          // the HB slot uses a custom view
                LED_Color[i][_R] = r;                                    // store the left-half red channel
                LED_Color[i][_G] = g;                                    // store the left-half green channel
                LED_Color[i][_B] = b;                                    // store the left-half blue channel
                _hbRightR = r; _hbRightG = g; _hbRightB = b;             // mirror into the right half (single-color assumption)
                updateHeartbeatPattern();                                // repaint the HB pattern view
                continue;                                                // done with this index
            }

            int startColor = Color.argb(255,
                    LED_Color[i][_R], LED_Color[i][_G], LED_Color[i][_B]); // this LED's current color, for the crossfade start
            int target = Color.argb(255, r, g, b);                      // the new target color

            // Animate the gradient on the button background
            GradientDrawable dr = (GradientDrawable)
                    LED_BTN_Leds[i].getBackground().mutate();            // this button's mutable background
            dr.setGradientType(GradientDrawable.LINEAR_GRADIENT);       // ensure it's set up as a gradient
            dr.setOrientation(GradientDrawable.Orientation.LEFT_RIGHT); // orientation (irrelevant once solid, harmless)

            ArgbEvaluator ev   = new ArgbEvaluator();                   // ARGB interpolator
            ValueAnimator  anim = ValueAnimator.ofFloat(0f, 1f);        // drives the 0..1 crossfade progress
            anim.setDuration(300);                                      // 300ms crossfade

            final int fi = i; // capture for lambda
            anim.addUpdateListener(a -> {                                // per-frame update callback
                float f = (float) a.getAnimatedValue();                  // current crossfade progress, 0..1
                int c  = (int) ev.evaluate(f, startColor, target);      // interpolated color
                dr.setColors(new int[]{c, c, c, c, c, c, c, c});        // apply as a flat 8-stop "gradient" (effectively solid)
            });
            anim.start();                                                // start the crossfade

            // Persist new colour
            LED_Color[i][_R] = r;                                       // store the new red channel
            LED_Color[i][_G] = g;                                       // store the new green channel
            LED_Color[i][_B] = b;                                       // store the new blue channel

            if (STS.isAmbilightOn() && _isAmbientZoneLed(fi)) {        // this LED is one of the COM/BED/LAMP ambient zones
                _updateHBFromAmbientZones();                            // recompute HB's mirrored color
            }

            // Update SaveDual button if a dual-context LED changed
            if (fi == LED_DUALCOLOR_CONTEXT[0] || fi == LED_DUALCOLOR_CONTEXT[1]) { // this LED is one of the dual-color context slots
                GradientDrawable drSave = _getGradient(LED_BTN_SaveDual); // the SaveDual button's gradient
                if (drSave != null) {                                    // background is a real gradient
                    int c0 = Color.argb(255,
                            LED_Color[LED_DUALCOLOR_CONTEXT[0]][_R],
                            LED_Color[LED_DUALCOLOR_CONTEXT[0]][_G],
                            LED_Color[LED_DUALCOLOR_CONTEXT[0]][_B]);     // left context color
                    int c1 = Color.argb(255,
                            LED_Color[LED_DUALCOLOR_CONTEXT[1]][_R],
                            LED_Color[LED_DUALCOLOR_CONTEXT[1]][_G],
                            LED_Color[LED_DUALCOLOR_CONTEXT[1]][_B]);     // right context color
                    drSave.setColors(new int[]{c0, c0, c0, c0, c1, c1, c1, c1}); // paint the button half-and-half
                }
                // HB's own view is not refreshed from here - see the same
                // note in _setColorNow()'s matching block.
            }

            // Update heartbeat pattern if HB LED changed
            if (fi == LED_HB) {                                         // (unreachable here since HB is handled above, kept for parity)
                updateHeartbeatPattern();                                // repaint the HB pattern view
            }
        }
    }

    // ========================================================
    //  Bulk colour apply (called by DATAr for device-pushed 'LK' frames)
    // ========================================================

    /**
     * Apply a colour to ONE button with the same 300 ms crossfade as
     * updateColor(), skipped entirely when the incoming colour already
     * matches LED_Color[i] (nothing changed, nothing to animate).
     *
     * Same target logic, persistence and SaveDual refresh as updateColor(),
     * just scoped to a single LED index instead of scanning/looping over
     * LED_TOTAL. Used for device→app state mirroring ('LK' bulk/scattered
     * frames); the interactive updateColor() is left untouched for user taps.
     *
     * @param i  LED index (bounds/ambilight guarded here).
     * @param r  Red   0-255
     * @param g  Green 0-255
     * @param b  Blue  0-255
     * @returns void — applies the color to one LED with an animated crossfade as a side effect.
     */
    private void _setColorNow(int i, int r, int g, int b) {        // applies a color to one LED, skipped if unchanged
        if (i == LED_HB_RIGHT_WIRE) {                                   // this is HB's synthetic right-half wire index
            // Stream owns HB while Ambilight/UDPRAW is capturing (mirrored
            // from COM/BED/LAMP instead - see _updateHBFromAmbientZones()),
            // same guard as LED_HB itself below.
            if (STS.isAmbilightOn()) return;                             // Ambilight owns HB right now
            if (r == _hbRightR && g == _hbRightG && b == _hbRightB) return; // no change - nothing to animate
            _hbRightR = r; _hbRightG = g; _hbRightB = b;                 // store the new right-half channels
            updateHeartbeatPattern();                                    // repaint the HB pattern view
            return;                                                      // done
        }
        if (i < 0 || i >= LED_TOTAL) return;                            // out-of-range index, ignore
        // Stream owns the Ambilight LEDs; HB is mirrored from COM/BED/LAMP
        // (_updateHBFromAmbientZones) and must not be overwritten by a raw
        // firmware value here (e.g. the disabled HB effect reporting "off").
        if (STS.isAmbilightOn() && (i < LED_AMBILIGHT || i == LED_HB)) return; // Ambilight owns this LED right now

        if (r == LED_Color[i][_R] && g == LED_Color[i][_G] && b == LED_Color[i][_B]) {
            return;                                                    // same colour already set
        }

        // HB LED is now a HeartbeatPatternView - update it directly. Also
        // mirrors the right half to match (single-colour assumption) so an
        // optimistic local update doesn't show a stale-right "dual" flash
        // until the real wire-61 confirmation lands moments later.
        if (i == LED_HB) {                                              // the HB slot uses a custom view
            LED_Color[i][_R] = r;                                        // store the left-half red channel
            LED_Color[i][_G] = g;                                        // store the left-half green channel
            LED_Color[i][_B] = b;                                        // store the left-half blue channel
            _hbRightR = r; _hbRightG = g; _hbRightB = b;                 // mirror into the right half (single-color assumption)
            updateHeartbeatPattern();                                    // repaint the HB pattern view
            return;                                                      // done
        }

        int startColor = Color.argb(255,
                LED_Color[i][_R], LED_Color[i][_G], LED_Color[i][_B]);  // this LED's current color, for the crossfade start

        int target = Color.argb(255, r, g, b);                          // the new target color

        GradientDrawable dr = (GradientDrawable)
                LED_BTN_Leds[i].getBackground().mutate();                // this button's mutable background
        dr.setGradientType(GradientDrawable.LINEAR_GRADIENT);           // ensure it's set up as a gradient
        dr.setOrientation(GradientDrawable.Orientation.LEFT_RIGHT);     // orientation (irrelevant once solid, harmless)

        ArgbEvaluator ev   = new ArgbEvaluator();                       // ARGB interpolator
        ValueAnimator  anim = ValueAnimator.ofFloat(0f, 1f);            // drives the 0..1 crossfade progress
        anim.setDuration(300);                                          // 300ms crossfade
        anim.addUpdateListener(a -> {                                    // per-frame update callback
            float f = (float) a.getAnimatedValue();                     // current crossfade progress, 0..1
            int c  = (int) ev.evaluate(f, startColor, target);          // interpolated color
            dr.setColors(new int[]{c, c, c, c, c, c, c, c});            // apply as a flat 8-stop "gradient" (effectively solid)
        });
        anim.start();                                                    // start the crossfade

        LED_Color[i][_R] = r;                                           // store the new red channel
        LED_Color[i][_G] = g;                                           // store the new green channel
        LED_Color[i][_B] = b;                                           // store the new blue channel

        if (STS.isAmbilightOn() && _isAmbientZoneLed(i)) {              // this LED is one of the COM/BED/LAMP ambient zones
            _updateHBFromAmbientZones();                                // recompute HB's mirrored color
        }

        if (i == LED_DUALCOLOR_CONTEXT[0] || i == LED_DUALCOLOR_CONTEXT[1]) { // this LED is one of the dual-color context slots
            GradientDrawable drSave = _getGradient(LED_BTN_SaveDual);   // the SaveDual button's gradient
            if (drSave != null) {                                        // background is a real gradient
                int c0 = Color.argb(255,
                        LED_Color[LED_DUALCOLOR_CONTEXT[0]][_R],
                        LED_Color[LED_DUALCOLOR_CONTEXT[0]][_G],
                        LED_Color[LED_DUALCOLOR_CONTEXT[0]][_B]);         // left context color
                int c1 = Color.argb(255,
                        LED_Color[LED_DUALCOLOR_CONTEXT[1]][_R],
                        LED_Color[LED_DUALCOLOR_CONTEXT[1]][_G],
                        LED_Color[LED_DUALCOLOR_CONTEXT[1]][_B]);         // right context color
                drSave.setColors(new int[]{c0, c0, c0, c0, c1, c1, c1, c1}); // paint the button half-and-half
            }
            // HB's own view is deliberately NOT refreshed from here anymore -
            // it's driven exclusively by the real wire-60/61 colours (see
            // updateHeartbeatPattern()), never by what's merely staged in
            // the dual-colour picker. Staging a new combo here used to
            // immediately repaint HB's live view too, before anything was
            // actually sent - confusing, since HB would appear to change
            // colour on its own with no real device change behind it.
        }
    }

    // ========================================================
    //  HB effect simulation (called by STS/DATAr)
    // ========================================================

    /** Zone index bounds - must match Arduino firmware (LED_START_I_COM/BED/LAMP). */
    private static final int ZONE_COM_START = 30, ZONE_COM_END = 40;   // 10 LEDs                    // COM zone LED index bounds
    private static final int ZONE_BED_LAMP_START = 42, ZONE_BED_LAMP_END = 60; // BED(8) + LAMP(10), contiguous // BED+LAMP zone LED index bounds

    /**
     * Reports whether a LED index falls in one of the ambient (COM/BED/LAMP) zones.
     *
     * @param i LED index to check.
     * @returns true if the index is in the COM or BED/LAMP zone.
     */
    private boolean _isAmbientZoneLed(int i) {                     // reports whether a LED index is in an ambient zone
        return (i >= ZONE_COM_START && i < ZONE_COM_END)               // in the COM zone
                || (i >= ZONE_BED_LAMP_START && i < ZONE_BED_LAMP_END); // or in the BED/LAMP zone
    }

    /** Below this (per max colour channel) the COM/BED/LAMP average counts as "no real colour yet". */
    private static final int AMBIENT_MIRROR_MIN_BR = 20;               // minimum brightness for the ambient-zone average to count

    /**
     * While Ambilight/UDPRAW is capturing, the firmware disables the HB effect
     * entirely (HB::StartEffect() bails when UDPRAW is active) and TV LEDs get
     * a local rainbow instead of the raw per-pixel capture stream - so HB has
     * no meaningful colour of its own either. Mirror it to the average of the
     * COM/BED/LAMP ambient zones instead, recomputed whenever any of them change.
     *
     * Never dims HB to black: if those zones haven't produced a real (bright
     * enough) colour yet, HB just keeps showing whatever it last had - it
     * should stay visibly lit the whole time Ambilight is active, never "off".
     *
     * @returns void — mirrors HB's color to the ambient-zone average as a side effect.
     */
    private void _updateHBFromAmbientZones() {                      // mirrors HB's color to the ambient-zone average
        if (!STS.isAmbilightOn()) return;                               // only applies while Ambilight is capturing
        long sumR = 0, sumG = 0, sumB = 0;                              // running channel sums
        int count = 0;                                                  // number of LEDs averaged
        for (int i = ZONE_COM_START; i < ZONE_COM_END; i++) {           // walk the COM zone
            sumR += LED_Color[i][_R]; sumG += LED_Color[i][_G]; sumB += LED_Color[i][_B]; count++; // accumulate its channels
        }
        for (int i = ZONE_BED_LAMP_START; i < ZONE_BED_LAMP_END; i++) { // walk the BED/LAMP zone
            sumR += LED_Color[i][_R]; sumG += LED_Color[i][_G]; sumB += LED_Color[i][_B]; count++; // accumulate its channels
        }
        if (count == 0) return;                                         // nothing to average (shouldn't happen)
        int r = (int) (sumR / count), g = (int) (sumG / count), b = (int) (sumB / count); // compute the average color
        if (Math.max(r, Math.max(g, b)) < AMBIENT_MIRROR_MIN_BR) return; // too dark - keep HB as-is, don't turn it off

        LED_Color[LED_HB][_R] = r;                                      // store the averaged red channel
        LED_Color[LED_HB][_G] = g;                                      // store the averaged green channel
        LED_Color[LED_HB][_B] = b;                                      // store the averaged blue channel
        updateHeartbeatPattern();                                       // repaint the HB pattern view
    }

    /**
     * Forwards the TV on/off edge to HBFx so it can (re)start/stop the local HB effect replay.
     *
     * @param tvOn New TV on/off state.
     * @returns void — forwards the edge to HBFx as a side effect.
     */
    public void notifyTvOnChanged(boolean tvOn) {                   // forwards a TV on/off edge to HBFx
        Log.d(TAG, "notifyTvOnChanged(" + tvOn + ")");                  // log the edge
        if (HBFx != null) HBFx.onTvOnChanged(tvOn);                    // forward to the simulator
    }

    /**
     * Forwards the Ambilight/UDPRAW on/off edge to HBFx (which stops the
     * simulator while active, matching firmware) and syncs HB to the current
     * COM/BED/LAMP average right away.
     *
     * @param on New Ambilight/UDPRAW on/off state.
     * @returns void — forwards the edge to HBFx and resyncs HB's color as a side effect.
     */
    public void notifyAmbilightChanged(boolean on) {                // forwards an Ambilight/UDPRAW on/off edge to HBFx
        Log.d(TAG, "notifyAmbilightChanged(" + on + ")");               // log the edge
        if (HBFx != null) HBFx.onAmbilightChanged(on);                  // forward to the simulator
        if (on) _updateHBFromAmbientZones();                            // resync HB's mirrored color immediately
    }

    /**
     * Forwards a changed HB effect setting (32/33/34) to HBFx.
     *
     * @param settingId The changed setting's id.
     * @returns void — forwards the setting change to HBFx as a side effect.
     */
    public void notifyHBSettingChanged(int settingId) {             // forwards a changed HB effect setting to HBFx
        if (HBFx != null) HBFx.onHBSettingChanged(settingId);          // forward to the simulator
    }

    /**
     * Forwards a Motion COM/BED on/off edge to HBFx so it can show a locally-
     * generated random HB pattern while motion is active with RANDOM COLOR on
     * (the wire protocol only ever reports one of the 178 independently-
     * random pixel colours the firmware actually assigns - see HBFx's
     * class-level note and onMotionChanged()).
     *
     * @param active New motion active/inactive state.
     * @returns void — forwards the edge to HBFx as a side effect.
     */
    public void notifyMotionChanged(boolean active) {                // forwards a Motion COM/BED on/off edge to HBFx
        Log.d(TAG, "notifyMotionChanged(" + active + ")");             // log the edge
        if (HBFx != null) HBFx.onMotionChanged(active);                // forward to the simulator
    }

    /**
     * Forwards a changed MOTION RANDOM COLOR setting (10) to HBFx.
     *
     * @returns void — forwards the setting change to HBFx as a side effect.
     */
    public void notifyMotionRandomSettingChanged() {                // forwards a changed MOTION RANDOM COLOR setting to HBFx
        if (HBFx != null) HBFx.onMotionRandomSettingChanged();         // forward to the simulator
    }

    /**
     * Called by HBFx once it stops animating, so the view falls back to the normal static/dual paint.
     *
     * @returns void — repaints HB's normal static/dual view as a side effect.
     */
    public void onHBEffectSimulatorStopped() {                      // repaints HB's normal view once the simulator stops
        updateHeartbeatPattern();                                       // repaint from the real stored colors
    }

    /**
     * Paint a contiguous run [start, start+count) to one colour, each pixel
     * crossfading over 300 ms via _setColorNow() (skipped per-pixel if the
     * colour is unchanged). Backs the 'LK' FILL record.
     *
     * @param start  first LED index
     * @param count  run length
     * @param r      Red   0-255
     * @param g      Green 0-255
     * @param b      Blue  0-255
     * @returns void — paints the contiguous run as a side effect.
     */
    public void updateColorBulk(int start, int count, int r, int g, int b) { // paints a contiguous run of LEDs to one color
        Log.v(TAG, "updateColorBulk(start=" + start + " count=" + count + " rgb=" + r + "," + g + "," + b + ")"); // verbose log of the request
        int end = start + count;                                        // exclusive end index
        for (int i = start; i < end && i < LED_TOTAL; i++) {            // walk the run, bounded by LED_TOTAL
            if (i < 0) continue;                                        // guard against a negative start
            _setColorNow(i, r, g, b);                                   // apply the color to this LED
        }
    }

    /**
     * Paint a set of scattered LEDs, each its own colour, crossfading over
     * 300 ms via _setColorNow() (skipped per-pixel if unchanged).
     * Backs the 'LK' SETN record.
     *
     * @param idx  LED indices
     * @param rgb  matching [n][3] colours ({r,g,b} per entry)
     * @returns void — paints the scattered LEDs as a side effect.
     */
    public void updateColors(int[] idx, int[][] rgb) {              // paints a set of scattered LEDs, each its own color
        if (idx == null || rgb == null) return;                         // nothing to apply
        int n = Math.min(idx.length, rgb.length);                       // guard against mismatched array lengths
        Log.v(TAG, "updateColors(" + n + " LEDs)");                    // verbose log of the batch size
        for (int k = 0; k < n; k++) {                                    // walk every entry
            _setColorNow(idx[k], rgb[k][_R], rgb[k][_G], rgb[k][_B]);  // apply this entry's color
        }
    }

    // ========================================================
    //  Brightness helpers (called by DATAr)
    // ========================================================

    /**
     * Update the brightness SeekBar to a received value.
     * Called by DATAr when the brightness telemetry opcode is received from Arduino.
     *
     * @param brightness  0-255
     * @returns void — updates the brightness slider and label as a side effect.
     */
    public void setBrightnessProgress(int brightness) {             // updates the brightness slider to a received value
        LED_Brightness.setProgress(brightness);                        // move the slider
        _updateBrightnessLabel(brightness);                            // refresh the label
    }

    /**
     * Set the maximum allowed brightness on the SeekBar.
     * Called by DATAr when the max-brightness telemetry opcode is received from Arduino.
     *
     * @param maxBrightness  Maximum brightness (hardware limit).
     * @returns void — reconfigures the slider's maximum as a side effect.
     */
    public void setMaxBrightness(int maxBrightness) {                // reconfigures the slider's maximum allowed value
        LED_Brightness.getConfigBuilder()
                .min(0).max(maxBrightness).progress(0).build();        // rebuild the slider's range
    }

    // ========================================================
    //  SaveDual button lock / unlock  (called by STS)
    // ========================================================

    /**
     * Lock the SaveDual button (used when AmbientMode or Ambilight is ON).
     * Applies strikethrough text and disables interaction.
     *
     * @returns void — locks the SaveDual button as a side effect.
     */
    public void lockSaveDual() {                                    // locks the SaveDual button
        LED_BTN_SaveDual.setPaintFlags(
                LED_BTN_SaveDual.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG); // apply strikethrough text
        LED_BTN_SaveDual.setEnabled(false);                             // disable interaction
    }

    /**
     * Unlock the SaveDual button (normal operating state).
     *
     * @returns void — unlocks the SaveDual button as a side effect.
     */
    public void unlockSaveDual() {                                  // unlocks the SaveDual button
        LED_BTN_SaveDual.setPaintFlags(0);                              // clear strikethrough
        LED_BTN_SaveDual.setEnabled(true);                              // re-enable interaction
    }

    // ========================================================
    //  Theming
    // ========================================================
    /**
     * Re-tints every theme-aware accent on the LEDS screen: the action
     * buttons (DeselectAll/Off/SelectAll/ColorPicker/Send/SaveDual),
     * the brightness bar + its label/value/steppers, the bed/lamp
     * alignment-hint icons, the RGB input glow, and the per-LED +
     * saved/random dual-colour swatch borders. Called once from
     * init(), and again by SettingsManager.applyTheme() after a live
     * theme switch.
     *
     * @returns void — re-tints every theme-aware accent on the LEDS screen as a side effect.
     */
    public void applyThemeColors() {                                // re-tints every theme-aware accent on the LEDS screen
        int muted  = ThemeManager.getColor(Main, R.color.text_muted_grey); // muted label color
        int accent = ThemeManager.getColor(Main, R.color.skbar_settings_title); // accent color
        int value  = ThemeManager.getColor(Main, R.color.text_default);  // value/thumb color
        int label  = ThemeManager.getColor(Main, R.color.skbar_upper_text); // section label color
        int glow   = ThemeManager.getColor(Main, R.color.text_glow_shadow); // RGB input glow color

        if (LED_BTN_DeselectALL != null) LED_BTN_DeselectALL.setTextColor(muted); // theme the deselect-all button
        if (LED_BTN_SelectALL   != null) LED_BTN_SelectALL.setTextColor(muted);   // theme the select-all button
        if (LED_BTN_LedsOFF     != null) LED_BTN_LedsOFF.setTextColor(muted);     // theme the all-off button
        if (LED_BTN_ColorPicker != null) LED_BTN_ColorPicker.setTextColor(muted); // theme the color-picker button
        if (LED_BTN_SendColor   != null) LED_BTN_SendColor.setTextColor(muted);   // theme the send-color button
        if (LED_BTN_SaveDual    != null) LED_BTN_SaveDual.setTextColor(muted);    // theme the save-dual button

        if (LED_BrightnessText      != null) LED_BrightnessText.setTextColor(label);       // theme the brightness section label
        if (LED_BrightnessValue     != null) LED_BrightnessValue.setTextColor(value);      // theme the numeric value label
        if (LED_BrightnessStepMinus != null) LED_BrightnessStepMinus.setTextColor(accent); // theme the decrement stepper
        if (LED_BrightnessStepPlus  != null) LED_BrightnessStepPlus.setTextColor(accent);  // theme the increment stepper
        if (LED_Brightness          != null) {                          // slider exists
            LED_Brightness.setTrackColor(ThemeManager.getColor(Main, R.color.skbar_track_color)); // theme the empty track
            LED_Brightness.setSecondTrackColor(ThemeManager.getColor(Main, R.color.skbar_second_track_color)); // theme the filled track
            LED_Brightness.setThumbColor(value);                        // theme the thumb
        }

        if (LED_Icon_Bed  != null) LED_Icon_Bed.setColorFilter(value);  // theme the bed alignment-hint icon
        if (LED_Icon_Lamp != null) LED_Icon_Lamp.setColorFilter(value); // theme the lamp alignment-hint icon

        // DeselectAll/SelectAll/LedsOFF use md_transparent (a GradientDrawable,
        // transparent fill, no stroke) on purpose - they sit borderless inside
        // _btns_and_colors, which already owns the single panel stroke below.
        // Do NOT tintFrameStroke them - md_transparent IS a GradientDrawable,
        // so it would silently grow its own 2dp border -> double-stroke/grid look.
        ThemeManager.tintFrameStroke(Main, LED_BTN_ColorPicker, R.color.stroke_line_color); // theme the color-picker button's border
        ThemeManager.tintFrameStroke(Main, LED_BTN_SaveDual,    R.color.stroke_line_color); // theme the save-dual button's border
        ThemeManager.tintFrameStroke(Main, Main.findViewById(R.id._btns_and_colors), R.color.stroke_line_color); // theme the panel's outer border

        android.view.View innerDivider = Main.findViewById(R.id._fake_line); // the inner divider line
        if (innerDivider != null) {                                     // layout actually has it
            innerDivider.setBackgroundColor(ThemeManager.getColor(Main, R.color.stroke_line_color)); // theme it
        }

        // SEND button's background is a SOLID fill (no stroke) using stroke_line_color
        if (LED_BTN_SendColor != null) {                                // send button exists
            android.graphics.drawable.Drawable sendBg = LED_BTN_SendColor.getBackground(); // its current background
            if (sendBg instanceof android.graphics.drawable.GradientDrawable) { // only re-tint if it's the expected type
                android.graphics.drawable.GradientDrawable g =
                        (android.graphics.drawable.GradientDrawable) sendBg.mutate(); // mutable copy
                g.setColor(ThemeManager.getColor(Main, R.color.stroke_line_color)); // solid themed fill
                LED_BTN_SendColor.setBackground(g);                      // apply it back
            }
        }

        // Every LED colour-swatch button has its own 2dp stroke (border) - theme that too,
        // independently of its solid/gradient fill which already reflects the actual LED colour.
        // Selected LEDs are skipped here: their stroke is owned by the shared
        // breathing-pulse ValueAnimator (_startSelectStroke) and would otherwise be
        // overwritten on every theme switch, fighting the animation each frame.
        int swatchStroke = ThemeManager.getColor(Main, R.color.stroke_line_color); // themed swatch border color
        float strokeDp = Main.getResources().getDisplayMetrics().density; // dp-to-px scale factor
        for (int i = 0; i < LED_BTN_Leds.length; i++) {                 // walk every per-LED button
            Button ledBtn = LED_BTN_Leds[i];                             // this LED's button
            if (ledBtn == null) continue;                                // no button here (e.g. the HB slot)
            if (LED_SelectPulseSet.contains(i)) continue; // shared pulse owns this stroke
            android.graphics.drawable.Drawable bg = ledBtn.getBackground(); // its current background
            if (bg instanceof android.graphics.drawable.GradientDrawable) { // only re-tint if it's the expected type
                ((android.graphics.drawable.GradientDrawable) bg.mutate())
                        .setStroke(Math.round(2 * strokeDp), swatchStroke); // apply the themed border
            }
        }

        // Saved/random dual-colour swatches (LED_BTN_DualColor) paint their own
        // border by hand (DualColorDrawable - see its class doc for why a plain
        // GradientDrawable stroke can't be reused there), so it needs the same
        // theme colour pushed into it explicitly here.
        for (Button dualBtn : LED_BTN_DualColor) {                      // walk every dual-color popup swatch
            if (dualBtn == null) continue;                               // slot not populated
            android.graphics.drawable.Drawable dBg = dualBtn.getBackground(); // its current background
            if (dBg instanceof DualColorDrawable) {                     // only re-tint if it's the expected type
                ((DualColorDrawable) dBg).setStroke(2 * strokeDp, swatchStroke); // apply the themed border
            }
        }

        for (EditText e : LED_EDIT_CustomRGB) {                         // walk each RGB input field
            if (e != null) e.setShadowLayer(4, 3, 3, glow);             // apply the themed glow shadow
        }
    }

    // ========================================================
    //  Accessors
    // ========================================================

    /**
     * Returns the current random dual-colour hex string.
     *
     * @returns Current random dual-colour hex string (12 chars: LLLLLLRRRRRR)
     */
    public String getRandDualColorHex() {                           // returns the current random dual-color hex string
        return LED_RandDualColor;                                       // the cached hex string
    }

    // ========================================================
    //  Utility
    // ========================================================

    /**
     * Convert a 6-character hex colour string to an int[3] {R, G, B}.
     *
     * @param hex  6-char hex string, e.g. "FF3C00"
     * @returns int[] { R, G, B } each 0-255
     */
    private int[] _hexToRgb(String hex) {                           // converts a 6-char hex color string to {R,G,B}
        return new int[]{
            Integer.parseInt(hex.substring(0, 2), 16),                  // red channel, first 2 hex chars
            Integer.parseInt(hex.substring(2, 4), 16),                  // green channel, next 2 hex chars
            Integer.parseInt(hex.substring(4, 6), 16)                   // blue channel, last 2 hex chars
        };
    }

    /**
     * Safely extracts a GradientDrawable from a View's background, even if it's
     * wrapped in an InsetDrawable (e.g. from _stroke_line.xml).
     *
     * @param v View whose background to extract a GradientDrawable from.
     * @returns The GradientDrawable, or null if the background isn't (or doesn't wrap) one.
     */
    private GradientDrawable _getGradient(View v) {                 // safely extracts a GradientDrawable from a view's background
        if (v == null) return null;                                     // no view - nothing to extract
        Drawable d = v.getBackground();                                 // the view's current background
        if (d == null) return null;                                     // no background set
        d = d.mutate();                                                  // get a mutable copy
        if (d instanceof GradientDrawable) {                            // background is directly a GradientDrawable
            return (GradientDrawable) d;                                 // return it directly
        } else if (d instanceof InsetDrawable) {                        // background is wrapped in an InsetDrawable
            Drawable inner = ((InsetDrawable) d).getDrawable();          // unwrap to the inner drawable
            if (inner instanceof GradientDrawable) {                    // the inner drawable is a GradientDrawable
                return (GradientDrawable) inner;                         // return the unwrapped drawable
            }
        }
        return null;                                                    // neither case matched
    }

    // ========================================================
    //  Heartbeat Pattern Color Updates
    // ========================================================

    /**
     * Update the heartbeat pattern view with the current HB LED color.
     * Handles static color and dual color modes.
     *
     * @returns void — repaints the HB pattern view as a side effect.
     */
    public void updateHeartbeatPattern() {                          // repaints the HB pattern view from its real stored colors
        if (LED_HeartbeatPattern == null) return;                      // view not bound yet
        if (HBFx != null && HBFx.isActive()) return; // simulator owns the view while an HB effect is animating

        int hbIndex = LED_HB;                                           // the HB slot's index

        // Dual-vs-solid is decided by comparing HB's own two real halves
        // (left = LED_Color[LED_HB], right = _hbRightR/G/B, both fed by the
        // firmware's wire indices 60/61 - see _setColorNow()) - never from
        // the HB_Dual setting, which can disagree with what's actually lit
        // (e.g. toggled from Settings alone, with nothing re-colouring the
        // strip). While Ambilight/UDPRAW is capturing, HB always shows the
        // single COM/BED/LAMP-mirrored colour written by
        // _updateHBFromAmbientZones() instead - dual doesn't apply there,
        // the right half would just be a stale/frozen leftover.
        boolean dual = !STS.isAmbilightOn()
                && !(LED_Color[hbIndex][_R] == _hbRightR
                     && LED_Color[hbIndex][_G] == _hbRightG
                     && LED_Color[hbIndex][_B] == _hbRightB);           // true only if the two real halves actually differ

        if (dual) {                                                     // halves differ - render as a split
            int leftColor  = Color.argb(255, LED_Color[hbIndex][_R], LED_Color[hbIndex][_G], LED_Color[hbIndex][_B]); // pack the left color
            int rightColor = Color.argb(255, _hbRightR, _hbRightG, _hbRightB); // pack the right color
            LED_HeartbeatPattern.setDualColor(leftColor, rightColor);   // paint the split
        } else {                                                        // halves match - render as solid
            int color = Color.argb(255, LED_Color[hbIndex][_R], LED_Color[hbIndex][_G], LED_Color[hbIndex][_B]); // pack the single color
            LED_HeartbeatPattern.setStaticColor(color);                 // paint it solid
        }

        // Update selection state
        if (LED_Selected[hbIndex]) {                                    // HB is currently selected
            LED_HeartbeatPattern.setSelected(true);                     // reflect it in the view
        } else {                                                        // HB is not selected
            LED_HeartbeatPattern.setSelected(false);                    // reflect it in the view
        }
    }
}


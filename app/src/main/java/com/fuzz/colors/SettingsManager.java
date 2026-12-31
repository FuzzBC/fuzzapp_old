package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        SettingsManager.java
 * Description: Alias: SET. Defines and stores all 40 Arduino settings
 *              (SET_Info list), each tagged with a CATEGORY (which section
 *              it lives in) and a TYPE (which widget renders it). Defines
 *              and stores all category sections (CAT_Info list), each a
 *              title + an empty row container. Builds every section
 *              PROGRAMMATICALLY from CAT_Info - inflating one
 *              item_settings_category per category into cat_sections_root
 *              - same as settings rows, no more one hand-written
 *              &lt;LinearLayout&gt; block per category in the XML. Builds
 *              every settings row PROGRAMMATICALLY from SET_Info -
 *              inflating one of three small row templates per row
 *              (item_setting_bar / item_setting_switch /
 *              item_setting_selectable) into the matching category
 *              container. Selectable rows with &gt;5 options open a
 *              centred modal popup (dimmed overlay + card, one row per
 *              named option) on tap; see _showOptionsPopup(). No more one
 *              hand-written XML block per setting. Handles the
 *              background-image picker SeekBar. Handles the TestMode
 *              SeekBar. Handles the Default / Enable-Disable buttons.
 *              Provides applyReceivedSetting() for DATAr to push incoming
 *              Arduino values into the UI. Exposes getHBDualValue() for
 *              LED colour logic.
 *
 *              How to use:
 *                1. Instantiate in Main before calling init():
 *                     SET = new SettingsManager(this, DATAs, STS);
 *                2. Must be initialised before LED (because LED reads SET):
 *                     SET.init();
 *                3. Called by DATAr when 'SiiVV' packets arrive:
 *                     SET.applyReceivedSetting(id, value)
 *                     SET.getSettingInfo(id)
 *                     SET.getSettingCount()
 *                4. Read by LED for HB dual-colour logic:
 *                     SET.getHBDualValue()
 *
 *              Adding / removing a setting: Add (or remove) one line in
 *              _populateSettings() - the row is built and placed
 *              automatically into its category's container, wherever that
 *              category lands among CAT_Info.
 *
 *              Adding / removing / reordering a CATEGORY (section): Add,
 *              remove, or reorder one line in _populateCategories() - the
 *              whole section (title + container + separator) is built and
 *              placed automatically. Nothing in the XML layout needs to
 *              change; only cat_sections_root needs to exist.
 *
 *              Reordering settings on screen WITHOUT touching Arduino ids:
 *              Every SettingInfo carries its own explicit Arduino EEPROM
 *              id as the first constructor argument. The on-screen order
 *              of rows (within a category) is simply the order of the
 *              .add() calls in _populateSettings() - but the id travels
 *              with the SettingInfo object, not with its position in that
 *              list. So moving an .add() line up or down only changes
 *              where it's drawn; it is sent/received with the same id as
 *              before. The only rule: never reuse an id, and never change
 *              an existing setting's id unless the Arduino firmware's
 *              EEPROM layout changes to match.
 *
 *              References used here (short aliases):
 *                Main = MainActivity, DATAs = DataSend, DATAr = DataReceive,
 *                LED = LEDManager, SET = SettingsManager (this class), STS = StatusManager
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.graphics.Typeface;                                     // bold/italic typeface for labels
import android.animation.Animator;                                    // animation lifecycle callback type
import android.animation.AnimatorListenerAdapter;                     // convenience listener base for the theme crossfade
import android.animation.ArgbEvaluator;                               // color interpolation for the theme crossfade
import android.animation.ValueAnimator;                               // drives the theme crossfade animation
import android.util.Log;                                              // diagnostic logging throughout setup
import android.view.LayoutInflater;                                   // inflates row/category templates
import android.view.View;                                             // generic view type (dividers, headers)
import android.view.ViewGroup;                                        // parent containers for inflated rows/sections
import android.view.animation.DecelerateInterpolator;                 // easing for popup/theme animations
import android.widget.Button;                                         // footer action buttons
import androidx.appcompat.widget.SwitchCompat;                        // switch-row toggle widget
import android.widget.TextView;                                       // label/value/chevron text views

import androidx.core.content.ContextCompat;                           // resolves color resources
import androidx.core.graphics.drawable.DrawableCompat;                // tints category stripe/divider drawables

import com.xw.repo.BubbleConfigBuilder;                                // configures BubbleSeekBar rows
import com.xw.repo.BubbleSeekBar;                                     // numeric bar-row slider widget

import java.util.ArrayList;                                            // backing list type for SET_Info/CAT_Info
import java.util.List;                                                 // list type for SET_Info/CAT_Info

public class SettingsManager {                                        // builds and drives the entire Settings panel

    // --------------------------------------------------------
    // Constants – must match Arduino firmware
    // --------------------------------------------------------
    /**
     * Total number of settings stored in Arduino EEPROM.
     * Sending setting index == SET_TOTAL triggers a full reset.
     */
    public final int SET_TOTAL = 50;                                 // total EEPROM setting slots; sending this index triggers a full reset

    /**
     * Arduino EEPROM id of the "DUAL COLOR" on/off setting.
     * Used by LED to decide whether the HB LED shows dual-colour.
     */
    public final int SET_HB_Dual   = 31;                             // EEPROM id of the HB DUAL COLOR setting

    /**
     * Arduino EEPROM id of Motion's "RANDOM COLOR" on/off setting (category
     * MOTION). Used by HBEffectSimulator to know when to show a locally-
     * generated random pattern on HB instead of the single flat colour the
     * wire protocol reports - the firmware assigns an independent random
     * colour to every one of the 178 physical HB pixels while motion+random
     * is active, which the single-slot wire protocol can't carry back.
     */
    public final int SET_MotionRandomColor = 10;                    // EEPROM id of Motion's RANDOM COLOR setting

    /**
     * Arduino EEPROM ids of the HB effect settings, read by
     * HBEffectSimulator to locally replay the firmware's HB animation.
     */
    public final int SET_HB_Effect        = 32;  /* idle HB effect, 0=static 1-14=animated (HB_EFFECT_HANDLERS) */
    public final int SET_HB_EffectSpeed   = 33;  /* idle HB effect frame period, ms */
    public final int SET_TvOnHBEffect     = 34;  /* HB effect played while TV is turning on (HB_ON_HANDLERS) */

    private final int LED_MAX_BAR_BRIGHTNESS    = 120;               // maximum brightness the app allows on the SeekBar
    private final int LED_MAX_LIMIT_MIN         = 20;                // lowest MAX BRIGHTNESS the board accepts (LED_MAX_LOWEST)
    private final int LED_MAX_LIMIT_MAX         = 255;               // highest one, the full LED level

    private final int LED_MAX_BAR_MAX_TIME      = 180;               // maximum time (seconds) for the off-effect timer

    /** Maximum brightness/clear delay (ms) for the SeekBar - still used by
        HB/DIFFUSER "EFFECT SPEED" (ids 33/44), which control actual pattern
        animation rate, unlike the TV/MOTION/AMBILIGHT/OTHER BR/CL DELAY
        settings this constant used to also bound (all removed - the
        firmware no longer reads any of them, see SettingsManager's TV
        category comment). */
    private final int LED_MAX_BAR_BRCL_DELAY    = 150;               // maximum HB/DIFFUSER effect-speed value, ms

    /**
     * Bar-row value ranges at or below this get per-value snap-stepping
     * (BubbleConfigBuilder#sectionCount / #seekStepSection) instead of free
     * continuous dragging - see _buildBarRow(). Currently only the 1-10
     * BR/CL INCREMENTAL settings qualify.
     */
    private static final int _TINY_BAR_RANGE_THRESHOLD = 20;        // range at/below which a bar row snaps to per-value sections

    /**
     * thumbRadiusOnDragging (dp) applied to tiny-range bar rows only - large
     * enough that the section-mark dots it also sizes (see _buildBarRow())
     * clear the row template's 5dp track stroke instead of being painted
     * over by it.
     */
    private static final int _TINY_BAR_MARK_THUMB_RADIUS_DP = 12;   // enlarged thumb radius for tiny-range bar rows, dp

    // --------------------------------------------------------
    // Debug / TestMode string tables  (read-only)
    // --------------------------------------------------------
    /**
     * Debug category names shown in the debug dialog (pinned HEALTH row +
     * tabbed grid). Index sent to the SmartTV via DATAs.sendDebug(index)
     * as DIAG_HEALTH's `category` field - the order here MUST match
     * Diag.h's DIAG::Category enum exactly, or the grid fires the wrong
     * dump. Index 0 (HEALTH) is pinned above the tabs in MainActivity's
     * dialog; 1-15 are grouped into tabs by SET_DebugFlagGroup[index-1]
     * (same grouping already used by the LOG FLAGS popup - category index
     * lines up with SET_DebugFlagModule index + 1 by construction, both
     * mirroring the firmware's DBG::Module order).
     *
     * Grew from 7 to 16 entries (2026-09) when the firmware's DIAG_HEALTH
     * grew from 7 categories to one real dump per DBG::Module (see
     * Diag.cpp) - this list no longer needs the "only what the firmware
     * has distinct data for" caveat the smaller list carried, since every
     * module now has one.
     */
    public final String[] SET_Debug = {                              // debug category names, index matches Diag.h's DIAG::Category enum
        "HEALTH", "NETWORK", "LED", "TV", "MOTION", "HEARTBEAT", "EEPROM",
        "AMBILIGHT", "CLIMATE", "LIGHT SENSOR", "APP LINK", "DIFFUSER",
        "MQTT", "MQTT CREDS", "TELNET", "SCHEDULER"
    };

    /**
     * One-line subtitles parallel to SET_Debug (grid UI only).
     * SET_Debug, SET_DebugSub and SET_DebugIcon are index-parallel and MUST
     * stay the same length - DebugGridAdapter.getView() indexes all three with
     * the same position and throws if any one is short.
     */
    public final String[] SET_DebugSub = {                           // debug category subtitles, index-parallel to SET_Debug
        "WiFi / RAM / all", "IP / RSSI / RTC", "strips / selection", "pin / status / log",
        "PIR / trigger log", "idle effect engine", "every setting", "UDP stream state",
        "temp / humidity", "lux / thresholds", "phone session", "aroma link",
        "broker state", "provisioned pair", "console state", "active tasks"
    };

    /** Emoji icons parallel to SET_Debug (grid UI only). */
    public final String[] SET_DebugIcon = {                          // debug category emoji icons, index-parallel to SET_Debug
        "📋", "📶", "🎨", "📺", "🏃", "💓", "💾", "📡",
        "🌡️", "💡", "📱", "🌬️", "☁️", "🔑", "🖥️", "⚙️"
    };

    /**
     * Runtime debug/verbose flag module names, shown in the "LOG FLAGS"
     * popup (see MainActivity._showDebugFlagsPopup()). Order and count
     * (15) MUST match the SmartTV's DebugConfig.h DBG::Module enum and
     * TestMode HTA's data.js module list exactly - it's the wire index
     * sent as SET_DEBUG_FLAGS' `module` field / the bit position read
     * back from TELEM_DEBUG_FLAGS.
     */
    public final String[] SET_DebugFlagModule = {                    // runtime debug-flag module names, wire-index order
        "NET", "LED", "TV", "MOTION", "HB", "EE", "UDPRAW",
        "BME", "LISENS", "APP", "DIF", "MQTT", "MQTTCRED", "TELNET", "TASK"
    };

    /**
     * Visual group id per SET_DebugFlagModule entry (index-parallel) -
     * purely a display grouping/colorizing aid, has no wire meaning.
     * 0=NETWORK, 1=VISUAL, 2=SENSOR, 3=SYSTEM - see MainActivity's
     * DEBUG_FLAG_GROUP_COLOR/DEBUG_FLAG_GROUP_NAME for the color+label
     * each id maps to.
     *
     * Reused (not duplicated) by the debug dialog's tab strip: SET_Debug
     * category index `c` (1-15) belongs to tab SET_DebugFlagGroup[c-1] -
     * true because DIAG::Category's index-1 and DBG::Module are the same
     * firmware ordering by construction, so one grouping table covers
     * both UIs.
     */
    public final int[] SET_DebugFlagGroup = {                        // visual group id per debug-flag module, display-only
        0, 1, 3, 2, 1, 3, 1,
        2, 2, 3, 3, 0, 0, 0, 3
    };

    /**
     * TestMode chip names. NONE sends the cancel command directly; every
     * other chip opens a TestModePopup with its own option list (see
     * _showTestModePopup()) which sends the matching @-command.
     */
    public final String[] SET_TestMode = {                           // TestMode chip names
        "NONE", "TV", "MOTION", "UDPRAW", "DIFFUSER", "LUX"
    };

    // --------------------------------------------------------
    // Settings metadata list
    // --------------------------------------------------------
    /**
     * SettingInfo for every setting 00-39.
     * Order here is purely VISUAL (top-to-bottom within a category) -
     * it has no bearing on which Arduino EEPROM id each entry uses.
     * Each entry stores: id, category, type, defaultValue, minValue,
     * maxValue, description, and optional named options[].
     */
    public List<SettingInfo> SET_Info = new ArrayList<>();          // every setting, in on-screen (visual) order

    /**
     * Same SettingInfo objects as SET_Info, but indexed by their Arduino
     * EEPROM id rather than by add()-order. This is the lookup DATAr/DATAs
     * and every send/receive path use - id is the only thing the Arduino
     * ever sees, so it's the only thing that should ever be used to find
     * a setting again.
     */
    private final SettingInfo[] SET_InfoById = new SettingInfo[SET_TOTAL]; // same settings, indexed by Arduino EEPROM id

    /**
     * CategoryInfo for every section (title + container), one per
     * SettingInfo.CAT_* constant. Order here is purely VISUAL - it's the
     * top-to-bottom order sections are inflated into cat_sections_root.
     */
    public List<CategoryInfo> CAT_Info = new ArrayList<>();          // every category section, in on-screen order

    /**
     * The empty row container LinearLayout that _buildCategorySections()
     * inflated for each category, indexed by CategoryInfo id (a
     * SettingInfo.CAT_* constant). This is the lookup _buildSettingsRows()
     * uses to find which container a given setting's rows go into - it
     * replaces the old per-category switch + 6 hardcoded _findContainer()
     * calls.
     */
    private final ViewGroup[] CAT_ContainerById = new ViewGroup[SettingInfo.CAT_TOTAL]; // each category's row container, by category id

    // --------------------------------------------------------
    // Views
    // --------------------------------------------------------
    /**
     * One RowViews per setting (index-matched to SET_Info), holding
     * whichever views that setting's row actually has. Built fresh by
     * _buildSettingsRows() every time init() runs.
     */
    private final RowViews[] SET_Rows = new RowViews[SET_TOTAL];    // per-setting row view bundle, indexed by EEPROM id

    public TextView SET_BG_Text;                                     // background-image label (tap to toggle filmstrip)


    /** Scroll wrapper around the filmstrip */

    public android.widget.LinearLayout SET_TESTMODE_ChipRow;        // TestMode chip-row container, chips added by _setupTestModeChips()

    /** Scroll wrapper around the TestMode chip row – GONE until user taps _testModeLabel */


    public Button SET_BTN_Info;                                      // opens the read-only button guide

    public Button SET_BTN_Default;                                   // resets all settings to their default values

    public Button SET_BTN_EnableDisable;                             // toggles the LED strip on/off (hardware enable/disable)

    public Button SET_BTN_Theme;                                     // opens the theme-picker popup

    /**
     * Category title + stripe Views built by _buildCategorySections(),
     * kept around so applyTheme() can re-tint them in place without
     * rebuilding (and losing) any live setting values.
     */
    private final List<TextView> _catTitleViews  = new ArrayList<>(); // every category title text view, for re-tinting
    private final List<View>     _catStripeViews = new ArrayList<>(); // every category header stripe, for re-tinting
    private final List<View>     _catLineViews   = new ArrayList<>(); // every category bottom glow divider, for re-tinting

    private TextView _testModeLabel;                                 // the TEST footer button / label

    /** Index of the currently-selected TestMode chip (0 = NONE), tracked so
     *  applyTheme() can re-highlight the right chip without a rebuild. */
    private int _activeTestMode = 0;                                 // currently-selected TestMode chip index (0 = NONE)

    /**
     * Holds whichever views a single setting row actually uses.
     * Only the fields relevant to si.type() are populated - the rest
     * stay null.
     */
    private static class RowViews {                                  // per-row view bundle, only relevant fields populated
        int type;                                                     // this row's SettingInfo.TYPE_* constant
        TextView label;                                               // row's left-aligned label
        /** Bar rows: numeric value on the right. Selectable rows: option name in the middle. */
        TextView value;                                               // bar-row value text, or selectable-row option text
        BubbleSeekBar seekBar;          // bar rows only
        View stepMinus, stepPlus;       // bar rows only - ±1 nudge buttons
        android.widget.CompoundButton checkBox; // switch rows only (CheckBox or SwitchCompat)
        View header;                    // selectable rows only - tap to open the options popup
        TextView chevron;               // selectable rows only - static ▾ dropdown indicator
        ViewGroup optionsContainer;      // selectable rows only - unused placeholder from the shared row layout
        TextView[] optionViews;          // chip rows only - one per chip, for highlighting
        View divider;                    // the 1dp line above this row - re-tinted with the rest
        /** Guards CheckBox's listener from firing on programmatic setChecked() calls. */
        boolean suppressSwitchEvent = false;                          // true while a programmatic setChecked() is in flight
    }

    // --------------------------------------------------------
    // References
    // --------------------------------------------------------
    /**
     * Main – used for:
     *   Main._Toast()         short user messages
     *   Main._Console()       debug console
     *   Main._ShakeButton()   button shake animation
     *   Main.startActivityForResult() – folder picker
     *   Main.bgImageList / bgImagesLoaded / bgImageSet  – BG image state
     *   Main._SetBackgroundImage()  – apply GIF background
     */
    private final MainActivity Main;                                 // back-reference to the hosting activity

    /**
     * DATAs – sends setting changes to the Arduino.
     * Alias: DATAs (DataSend)
     */
    private final DataSend DATAs;                                    // command sender for setting changes

    /**
     * STS – read for enable/disable LED state label.
     * Alias: STS (StatusManager)
     */
    private final StatusManager STS;                                 // status source for the Enable/Disable button label

    // --------------------------------------------------------
    // Constructor
    // --------------------------------------------------------
    /**
     * Creates the settings manager bound to its collaborators.
     *
     * @param main Running MainActivity (alias: Main).
     * @param udps DataSend instance (alias: DATAs).
     * @param sts  StatusManager instance (alias: STS).
     */
    public SettingsManager(MainActivity main, DataSend udps, StatusManager sts) { // stores all collaborator references
        this.Main = main;                                              // save activity back-reference
        this.DATAs = udps;                                             // save command sender reference
        this.STS  = sts;                                               // save status source reference
    }

    // ========================================================
    //  Initialisation  (call from Main.onCreate)
    // ========================================================

    /**
     * Populates SET_Info, builds all setting rows, and attaches all
     * listeners. Call once, AFTER setContentView() and BEFORE LED.init().
     *
     * @returns void — fully builds the settings panel as a side effect.
     */
    public void init() {                                             // orchestrates full settings-panel setup
        _bindViews();                                                  // bind footer buttons and labels
        _populateCategories();                                         // define category sections
        _buildCategorySections();                                      // inflate category sections into the layout
        _populateSettings();                                           // define all 40+ settings
        _buildSettingsRows();                                          // inflate each setting's row into its category
        _setupCategoryTabs();                                          // build the category tab bar
        _setupBackgroundButton();                                      // wire the BG footer button
        _setupTestModeButton();                                        // wire the TEST footer button
        _setupButtons();                                               // wire Info/Default/EnableDisable/Theme buttons
    }

    // --------------------------------------------------------
    // View binding
    // --------------------------------------------------------
    /**
     * Binds footer button/label views and applies initial static chrome.
     *
     * @returns void — binds views as a side effect.
     */
    private void _bindViews() {                                      // binds footer buttons and labels
        SET_BTN_Info          = Main.findViewById(R.id._btn_setting_info); // bind INFO button
        SET_BTN_Default       = Main.findViewById(R.id._btn_setting_default); // bind RESET button
        SET_BTN_EnableDisable = Main.findViewById(R.id._btn_en_dis);   // bind ENABLE/DISABLE button
        SET_BTN_Theme         = Main.findViewById(R.id._btn_theme);    // bind THEME button
        // The BG label became the footer BG button; Button extends TextView,
        // so MainActivity's existing setText() feedback still lands on it.
        SET_BG_Text           = Main.findViewById(R.id._btn_bg);       // bind BG button/label

        _testModeLabel        = Main.findViewById(R.id._btn_testmode); // bind TEST button/label
        _tintStaticChrome();                                           // apply initial theme colors to static chrome
    }

    /**
     * Re-tints the handful of static (non-row) settings-panel chrome:
     * TestMode label + the two fake-line separators.
     *
     * @returns void — retints views as a side effect.
     */
    private void _tintStaticChrome() {                              // retints TestMode label and static chrome
        // TEST is a plain footer button now, same as RESET / THEME / BG - it
        // must not keep the filled chip-pill background the inline label had.
        if (_testModeLabel != null) {                                  // view is bound
            _testModeLabel.setTextColor(ThemeManager.getColor(Main, R.color.skbar_settings_title)); // apply theme text color
        }

        // sv_setting / effInfo are now borderless (_stroke_line_settings / _panel_flat) -
        // do NOT tintFrameStroke them, it would just grow a 2dp border back on.
    }

    // --------------------------------------------------------
    // Category section definitions
    // --------------------------------------------------------
    /**
     * Defines all category sections, in on-screen (top-to-bottom) order.
     * Adding, removing, or reordering a line here is all it takes to add,
     * remove, or reorder a settings section - same as adding a setting is
     * just one line in _populateSettings().
     *
     * @returns void — populates {@code CAT_Info} as a side effect.
     */
    private void _populateCategories() {                            // defines category sections in display order
        CAT_Info.add(new CategoryInfo(SettingInfo.CAT_TV,        "TV",            "📺")); // TV section
        CAT_Info.add(new CategoryInfo(SettingInfo.CAT_DUALCOLOR, "DUAL COLOR",    "🎨")); // Dual Color section
        CAT_Info.add(new CategoryInfo(SettingInfo.CAT_MOTION,    "MOTION",        "🏃")); // Motion section
        CAT_Info.add(new CategoryInfo(SettingInfo.CAT_HB,        "HEARTBEAT",     "❤️")); // Heartbeat section
        CAT_Info.add(new CategoryInfo(SettingInfo.CAT_DIFFUSER,  "AROMA DIFFUSER","💧")); // Diffuser section
        CAT_Info.add(new CategoryInfo(SettingInfo.CAT_OTHER,     "OTHER",         "⚙️")); // Other section

        Log.d("CAT_Info", "CAT_Info size: " + CAT_Info.size());       // log the final category count
    }

    // --------------------------------------------------------
    // Category section building  (replaces the old per-category XML blocks)
    // --------------------------------------------------------
    /**
     * Walks CAT_Info, and for every category inflates one
     * item_settings_category section (title + empty row container +
     * separator) into cat_sections_root, in CAT_Info order. Stashes each
     * section's row container into CAT_ContainerById, so
     * _buildSettingsRows() can find it by category id afterwards.
     *
     * @returns void — inflates and populates {@code CAT_ContainerById} as a side effect.
     */
    private void _buildCategorySections() {                        // inflates one category section per category into root
        LayoutInflater inflater = LayoutInflater.from(Main);          // inflater bound to the activity's theme/resources
        ViewGroup root = _findContainer("cat_sections_root");         // root container all sections are inflated into

        for (CategoryInfo cat : CAT_Info) {                            // walk every defined category
            View section = inflater.inflate(R.layout.item_settings_category, root, false); // inflate this category's section template

            TextView title       = section.findViewById(R.id.cat_title); // section title text view
            TextView icon        = section.findViewById(R.id.cat_icon); // section icon text view
            View     stripe      = section.findViewById(R.id.cat_stripe); // gradient fade stripe under the header
            View     bottomLine  = section.findViewById(R.id.cat_bottom_line); // glow divider under the section
            ViewGroup container  = section.findViewById(R.id.cat_container); // empty row container for this category

            title.setText(cat.title());                                 // set the section title text
            title.setTextColor(ThemeManager.getColor(Main, R.color.skbar_settings_title)); // theme-resolved title color
            if (icon != null && cat.icon() != null) icon.setText(cat.icon()); // set the section icon, if any
            CAT_ContainerById[cat.id()] = container;                     // remember this container for row-building later

            _catTitleViews.add(title);                                   // remember this title for later re-tinting
            if (stripe != null) {                                        // this template has a stripe
                _catStripeViews.add(stripe);                              // remember for later re-tinting
                _tintCatStripe(stripe);                                   // apply initial theme tint
            }
            if (bottomLine != null) {                                    // this template has a bottom divider
                _catLineViews.add(bottomLine);                            // remember for later re-tinting
                _tintGlowDivider(bottomLine);                             // apply initial theme tint
            }

            root.addView(section);                                       // add the finished section to the layout
        }
    }

    /**
     * Re-tints a category header's gradient fade stripe to the active
     * theme's accent.
     *
     * @param stripe The stripe view to retint.
     * @returns void — updates the stripe's tint as a side effect.
     */
    private void _tintCatStripe(View stripe) {                     // retints a category header stripe to active theme
        _tintCatStripe(stripe, ThemeManager.getColor(Main, R.color.skbar_settings_title)); // delegate with the current theme accent
    }

    /**
     * Re-tints a category header's gradient fade stripe to an explicit
     * color (crossfade preview).
     *
     * @param stripe The stripe view to retint.
     * @param color  Explicit color to apply.
     * @returns void — updates the stripe's tint as a side effect.
     */
    private void _tintCatStripe(View stripe, int color) {          // retints a category stripe to an explicit color
        android.graphics.drawable.Drawable d = stripe.getBackground(); // stripe's current background drawable
        if (d == null) return;                                        // nothing to tint
        d = d.mutate();                                                // avoid affecting shared drawable state
        DrawableCompat.setTint(d, color);                              // apply the tint
        stripe.setBackground(d);                                       // reapply the mutated drawable
    }

    /**
     * Re-tints a glow divider (&#64;layout/_divider_glow include root:
     * halo + core) to the active theme's accent.
     *
     * @param dividerRoot The divider's root view.
     * @returns void — updates the divider's tint as a side effect.
     */
    private void _tintGlowDivider(View dividerRoot) {               // retints a glow divider to active theme
        _tintGlowDivider(dividerRoot, ThemeManager.getColor(Main, R.color.skbar_settings_title)); // delegate with the current theme accent
    }

    /**
     * Re-tints a glow divider's halo + core sub-views to an explicit
     * color.
     *
     * @param dividerRoot The divider's root view.
     * @param color       Explicit color to apply.
     * @returns void — updates the divider's tint as a side effect.
     */
    private void _tintGlowDivider(View dividerRoot, int color) {   // retints a glow divider to explicit color
        if (dividerRoot == null) return;                              // nothing to tint
        _tintDrawable(dividerRoot.findViewById(R.id.glow_halo), color); // tint the halo sub-view
        _tintDrawable(dividerRoot.findViewById(R.id.glow_core),  color); // tint the core sub-view
    }

    /**
     * Re-tints a single view's background drawable tint.
     *
     * @param v     The view to retint.
     * @param color Explicit color to apply.
     * @returns void — updates the view's background tint as a side effect.
     */
    private void _tintDrawable(View v, int color) {                 // retints a view's background drawable tint
        if (v == null) return;                                        // nothing to tint
        android.graphics.drawable.Drawable d = v.getBackground();      // view's current background drawable
        if (d == null) return;                                        // nothing to tint
        d = d.mutate();                                                // avoid affecting shared drawable state
        DrawableCompat.setTint(d, color);                              // apply the tint
        v.setBackground(d);                                            // reapply the mutated drawable
    }


    /**
     * Registers one setting: adds it to SET_Info (visual order = call
     * order) and indexes it by id into SET_InfoById (Arduino-facing
     * lookup). Use this instead of SET_Info.add() directly, or the two
     * structures will drift apart.
     *
     * @param si The setting to register.
     * @returns void — populates {@code SET_Info}/{@code SET_InfoById}, or logs an error and skips on a bad id.
     */
    private void _addSetting(SettingInfo si) {                     // registers a setting into list and id index
        int id = si.id();                                             // this setting's Arduino EEPROM id
        if (id < 0 || id >= SET_TOTAL) {                               // id out of the valid EEPROM range
            Log.e("SET_Info", "Setting [" + si.description()
                    + "] has out-of-range id " + id + " - SKIPPED");   // log and skip the bad entry
            return;
        }
        if (SET_InfoById[id] != null) {                                // another setting already claimed this id
            Log.e("SET_Info", "Duplicate id " + id + " - [" + si.description()
                    + "] collides with [" + SET_InfoById[id].description()
                    + "] - SKIPPED");                                   // log and skip the duplicate
            return;
        }
        SET_Info.add(si);                                              // add to the visual-order list
        SET_InfoById[id] = si;                                         // index by Arduino id
    }

    /**
     * Finds a setting by its Arduino EEPROM id (the only key DATAr/DATAs
     * ever use).
     *
     * @param id Arduino EEPROM setting id.
     * @returns The registered SettingInfo, or null if none.
     */
    private SettingInfo _byId(int id) {                             // finds a setting by its Arduino id
        return SET_InfoById[id];                                       // direct array lookup
    }

    /**
     * Defines all 40 settings.
     * SettingInfo(id, category, type, default, min, max, description [, options…])
     *   id        → the Arduino EEPROM id - this is what's sent/received over
     *               UDP. Reordering these .add() calls changes ONLY the
     *               on-screen row order within a category; it never changes
     *               which id a setting is wired to, because id lives on the
     *               SettingInfo object itself, not on its list position.
     *   max == 0  → options list (bar/selectable max = options.length-1)
     *   max == 1  → ON/OFF toggle (TYPE_SWITCH)
     *   max >  1  → numeric range [min..max]
     *
     * @returns void — populates {@code SET_Info}/{@code SET_InfoById} as a side effect.
     */
    private void _populateSettings() {                              // defines all setting rows/metadata
        // CAT_TV
        _addSetting(new SettingInfo(0, SettingInfo.CAT_TV, SettingInfo.TYPE_SELECTABLE, 10, 0, 0, "ON EFFECT", "default","random + static","mid to out (sep)", "mid to out (all)","half run","half run random", "4-anchor expand","2-anchor expand","COM scanner","TV center sweep", "liquid fill","pixel boot")); // TV ON effect picker
        _addSetting(new SettingInfo(1, SettingInfo.CAT_TV, SettingInfo.TYPE_SELECTABLE, 6, 0, 0, "OFF EFFECT", "default","delay (w tv off)","delay (all)", "Slow TV ~ C ~ UC ~ B ~ L","countdown", "bomb countdown","random half", "TV center sweep")); // TV OFF effect picker
        _addSetting(new SettingInfo(2, SettingInfo.CAT_TV, SettingInfo.TYPE_TIME_S, 0, 0, LED_MAX_BAR_MAX_TIME, "OFF EFFECT TIME")); // TV off-effect duration, seconds
        _addSetting(new SettingInfo(15, SettingInfo.CAT_TV, SettingInfo.TYPE_SELECTABLE, 2, 0, 0, "RANDOM COLOR START", "off","random colors","random dual")); // TV auto random-color-on-start mode
        _addSetting(new SettingInfo(47, SettingInfo.CAT_TV, SettingInfo.TYPE_BRIGHTNESS, 100, LED_MAX_LIMIT_MIN, LED_MAX_LIMIT_MAX, "MAX BRIGHTNESS")); // maximum brightness of the 12 V strips (TV, COM, uCOM, BED, LAMP)

        // CAT_DUALCOLOR - per-zone brightness used only when a dual color is
        // set (Led.cpp's setDualColorMapping() pulls each of these fresh from
        // EEPROM every time dual color is applied/re-applied - they don't
        // drive any other effect, hence their own tab instead of living
        // under TV). id 45 (HEARTBEAT) is the newly added zone - see
        // Globals.h's EE_HB_BRIGHTNESS.
        _addSetting(new SettingInfo(17, SettingInfo.CAT_DUALCOLOR, SettingInfo.TYPE_BRIGHTNESS, 7, 0, LED_MAX_BAR_BRIGHTNESS, "TV")); // TV zone dual-color brightness
        _addSetting(new SettingInfo(3, SettingInfo.CAT_DUALCOLOR, SettingInfo.TYPE_BRIGHTNESS, 7, 0, LED_MAX_BAR_BRIGHTNESS, "COM")); // COM zone dual-color brightness
        _addSetting(new SettingInfo(4, SettingInfo.CAT_DUALCOLOR, SettingInfo.TYPE_BRIGHTNESS, 40, 0, LED_MAX_BAR_BRIGHTNESS, "uCOM")); // UCOM zone dual-color brightness
        _addSetting(new SettingInfo(6, SettingInfo.CAT_DUALCOLOR, SettingInfo.TYPE_BRIGHTNESS, 5, 0, LED_MAX_BAR_BRIGHTNESS, "LAMP")); // LAMP zone dual-color brightness
        _addSetting(new SettingInfo(5, SettingInfo.CAT_DUALCOLOR, SettingInfo.TYPE_BRIGHTNESS, 40, 0, LED_MAX_BAR_BRIGHTNESS, "BED")); // BED zone dual-color brightness
        _addSetting(new SettingInfo(45, SettingInfo.CAT_DUALCOLOR, SettingInfo.TYPE_BRIGHTNESS, 7, 0, LED_MAX_BAR_BRIGHTNESS, "HEARTBEAT")); // HB zone dual-color brightness
        // ids 23-26 (TV ON/OFF # BR/CL DELAY + INCREMENTAL) removed - the
        // firmware no longer reads any of them. Led.cpp's dynamicInc()
        // + the shared SMOOTH_CHANGE_TICK_MS constant now drive both the
        // per-tick step size AND the animation tick rate for manual colour/
        // brightness changes and the automatic TV-on/off ambient effects
        // alike, so there's nothing left here to tune.

        // CAT_MOTION
        _addSetting(new SettingInfo(20, SettingInfo.CAT_MOTION, SettingInfo.TYPE_SELECTABLE, 3, 0, 0, "ON EFFECT", "default","from middle","line moving","random", "cascade","the collision", "right slide")); // Motion ON effect picker
        _addSetting(new SettingInfo(7, SettingInfo.CAT_MOTION, SettingInfo.TYPE_BRIGHTNESS, 40, 0, LED_MAX_BAR_BRIGHTNESS, "BRIGHTNESS")); // Motion zone brightness
        _addSetting(new SettingInfo(8, SettingInfo.CAT_MOTION, SettingInfo.TYPE_TIME_S, 120, 0, LED_MAX_BAR_MAX_TIME, "ON TIME")); // Motion hold-on duration, seconds
        _addSetting(new SettingInfo(10, SettingInfo.CAT_MOTION, SettingInfo.TYPE_SWITCH, 1, 0, 1, "RANDOM COLOR","off","on")); // Motion random-color toggle
        _addSetting(new SettingInfo(16, SettingInfo.CAT_MOTION, SettingInfo.TYPE_SWITCH, 1, 0, 1, "DIVIDE BRIGHTNESS","off","on")); // Motion divide-brightness toggle
        _addSetting(new SettingInfo(18, SettingInfo.CAT_MOTION, SettingInfo.TYPE_TIME_S, 60, 1, LED_MAX_BAR_MAX_TIME, "RENEW COLOR TIME")); // Motion color-renewal interval, seconds
        _addSetting(new SettingInfo(19, SettingInfo.CAT_MOTION, SettingInfo.TYPE_TIME_M, 60, 1, LED_MAX_BAR_MAX_TIME, "AUTO OFF TIME")); // Motion auto-off delay, minutes
        // ids 27/28 (BR/CL DELAY + INCREMENTAL) removed - same reasoning as
        // the TV category's ids 23-26 (see comment there).

        // CAT_HB
        _addSetting(new SettingInfo(31, SettingInfo.CAT_HB, SettingInfo.TYPE_SWITCH, 1, 0, 1, "DUAL COLOR","off","on")); // HB dual-color toggle
        _addSetting(new SettingInfo(32, SettingInfo.CAT_HB, SettingInfo.TYPE_SELECTABLE, 0, 0, 0, "EFFECT", "static","white move","heartbeat","random fade", "traveling shadow","expanding raindrops","colors", "shooting star random","random sparkling pop", "gliding aurora","the glitch matrix", "stochastic plasma","digital rain", "dual pulse sinusoidal", "rainbow wave pulse")); // HB idle effect picker
        _addSetting(new SettingInfo(33, SettingInfo.CAT_HB, SettingInfo.TYPE_TIME_MS, 8, 1, LED_MAX_BAR_BRCL_DELAY, "EFFECT SPEED")); // HB idle effect frame period, ms
        _addSetting(new SettingInfo(34, SettingInfo.CAT_HB, SettingInfo.TYPE_SELECTABLE, 3, 0, 0, "TV ON HB EFFECT", "fade on", "center bloom", "linear sweep", "quad point")); // HB TV-on effect picker
        _addSetting(new SettingInfo(46, SettingInfo.CAT_HB, SettingInfo.TYPE_BRIGHTNESS, 80, LED_MAX_LIMIT_MIN, LED_MAX_LIMIT_MAX, "MAX BRIGHTNESS")); // HeartBeat strip maximum brightness

        // CAT_DIFFUSER
        _addSetting(new SettingInfo(35, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_SELECTABLE, 0, 0, 0, "EFFECT", "Static", "Fade", "Pulse", "Random", "Rainbow", "Sparkle", "Fire", "Bounce", "Confetti")); // Diffuser strip effect picker
        _addSetting(new SettingInfo(43, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_BRIGHTNESS, 40, 0, LED_MAX_BAR_BRIGHTNESS, "BRIGHTNESS")); // Diffuser strip brightness
        _addSetting(new SettingInfo(48, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_BRIGHTNESS, 255, LED_MAX_LIMIT_MIN, LED_MAX_LIMIT_MAX, "MAX BRIGHTNESS")); // Diffuser strip maximum brightness
        _addSetting(new SettingInfo(44, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_TIME_MS, 30, 1, LED_MAX_BAR_BRCL_DELAY, "EFFECT SPEED")); // Diffuser effect frame period, ms
        _addSetting(new SettingInfo(36, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_SELECTABLE, 2, 0, 0, "MODE TV", "off", "continuous", "10 sec", "2h after sleep", "4h after sleep")); // Diffuser TV-trigger mode
        _addSetting(new SettingInfo(37, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_SELECTABLE, 1, 0, 0, "MODE MOTION", "off", "continuous", "10 sec", "2h after sleep", "4h after sleep")); // Diffuser Motion-trigger mode
        _addSetting(new SettingInfo(38, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_SELECTABLE, 3, 0, 0, "MODE UDPRAW", "off", "continuous", "10 sec", "2h after sleep", "4h after sleep")); // Diffuser Ambilight-trigger mode
        _addSetting(new SettingInfo(39, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_SELECTABLE, 2, 0, 0, "MODE AMBIENT", "off", "continuous", "10 sec", "2h after sleep", "4h after sleep")); // Diffuser AmbientMode-trigger mode
        _addSetting(new SettingInfo(40, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_TIME_M, 60, 1, 180, "IDLE WAIT MIN")); // Diffuser idle-pulse wait interval, minutes
        _addSetting(new SettingInfo(41, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_TIME_M, 10, 1, 180, "IDLE ON MIN")); // Diffuser idle-pulse on duration, minutes
        _addSetting(new SettingInfo(42, SettingInfo.CAT_DIFFUSER, SettingInfo.TYPE_SELECTABLE, 2, 0, 0, "MODE IDLE", "off", "continuous", "10 sec", "2h after sleep", "4h after sleep")); // Diffuser idle-pulse trigger mode

        // CAT_OTHER
        // ids 11/12 (BR/CL DELAY + INCREMENTAL, drove T_AMBIENT_MODE_ON's
        // fade) removed - same reasoning as the TV category's ids 23-26.
        // id 13 (BRIGHTNESS LUX INCREASE) removed - the lux-adaptive boost is
        // now a fixed firmware constant, no longer app-adjustable.
        // id 9 relocated here from the now-removed CAT_AMBILIGHT tab.
        _addSetting(new SettingInfo(9, SettingInfo.CAT_OTHER, SettingInfo.TYPE_BRIGHTNESS, 60, 0, LED_MAX_BAR_BRIGHTNESS, "AMBILIGHT BRIGHTNESS")); // Ambilight capture brightness
        _addSetting(new SettingInfo(14, SettingInfo.CAT_OTHER, SettingInfo.TYPE_TIME_S, 30, 0, LED_MAX_BAR_MAX_TIME, "TO OFF TIME")); // generic to-off delay, seconds
        _addSetting(new SettingInfo(21, SettingInfo.CAT_OTHER, SettingInfo.TYPE_TIME_M, 45, 1, LED_MAX_BAR_MAX_TIME, "AMBIENT MODE TIME")); // AmbientMode hold duration, minutes
        _addSetting(new SettingInfo(22, SettingInfo.CAT_OTHER, SettingInfo.TYPE_SELECTABLE, 4, 0, 0, "LED FPS",
                "15", "25", "30", "60", "90", "120", "150", "200", "240")); // LED refresh rate picker

        Log.d("SET_Info", "SET_Info size: " + SET_Info.size());        // log the final settings count
    }

    // --------------------------------------------------------
    // Settings row building  (replaces the old per-setting XML blocks)
    // --------------------------------------------------------
    /**
     * Walks SET_Info, and for every setting inflates the row template
     * that matches its type into the container that matches its
     * category. Containers come from CAT_ContainerById, built by
     * _buildCategorySections() - must run AFTER that, and after
     * _populateCategories().
     *
     * @returns void — inflates and places every setting's row.
     */
    private void _buildSettingsRows() {                             // inflates and places each setting's row view
        LayoutInflater inflater = LayoutInflater.from(Main);           // inflater bound to the activity's theme/resources

        for (int i = 0; i < SET_Info.size(); i++) {                    // walk every setting in visual order
            SettingInfo s = SET_Info.get(i);                            // this setting's metadata
            final int id = s.id(); // Arduino EEPROM id - NOT the loop/list position

            ViewGroup container = (s.category() >= 0 && s.category() < CAT_ContainerById.length)
                    ? CAT_ContainerById[s.category()]
                    : null;                                              // resolve this setting's category container
            if (container == null) {                                    // category has no container (misconfigured)
                Log.d("SET_Info", "No container for setting id " + id
                        + " (" + s.description() + "), category=" + s.category()); // log the missing container
                continue;                                                 // skip this setting's row
            }

            View row;                                                    // the built row view for this setting
            switch (s.type()) {                                          // dispatch by widget type
                case SettingInfo.TYPE_SWITCH:
                    row = _buildSwitchRow(inflater, container, id, s);   // ON/OFF switch row
                    break;
                case SettingInfo.TYPE_SELECTABLE:
                    row = (s.options().length <= 5)
                            ? _buildChipSelectableRow(inflater, container, id, s) // inline chip row for few options
                            : _buildSelectableRow(inflater, container, id, s);    // popup-driven row for many options
                    break;
                default: // TYPE_TIME, TYPE_DELAY, TYPE_INCREMENTAL, TYPE_BRIGHTNESS
                    row = _buildBarRow(inflater, container, id, s);      // numeric bar-slider row
                    break;
            }
            container.addView(row);                                     // add the built row to its category container
        }
    }

    // --------------------------------------------------------
    // Category tab bar
    // --------------------------------------------------------
    private int _activeTab = 0;                                      // active tab index, tracks which category section is currently shown

    private ValueAnimator _themeAnim;                                // in-flight theme-switch crossfade, if any, cancelled if a new theme is picked mid-animation

    /**
     * Builds one tab button per CategoryInfo, injects them into
     * settings_tab_row, and wires click to show/hide category sections.
     * Only the selected section is VISIBLE; all others GONE.
     *
     * @returns void — builds the tab bar and wires listeners as a side effect.
     */
    private void _setupCategoryTabs() {                             // builds category tab bar with click handlers
        android.widget.LinearLayout tabRow = Main.findViewById(R.id.settings_tab_row); // tab bar container
        if (tabRow == null) return;                                    // no tab bar in this layout

        float dp  = Main.getResources().getDisplayMetrics().density;   // density for dp-to-px conversions
        int padH  = (int)(8  * dp);                                     // horizontal tab padding, px
        int padV  = (int)(4  * dp);                                     // vertical tab padding, px
        int gap   = (int)(4  * dp);                                     // gap between tabs, px

        int colorActive   = ThemeManager.getColor(Main, R.color.skbar_settings_title); // selected-tab text/border color
        int colorInactive = ThemeManager.getColor(Main, R.color.skbar_upper_text); // unselected-tab text color

        android.graphics.drawable.GradientDrawable bgActive = new android.graphics.drawable.GradientDrawable(); // (unused local, kept from original) selected tab background template
        bgActive.setCornerRadius(4 * dp);                               // rounded tab corners
        bgActive.setColor(ThemeManager.getColor(Main, R.color.tab_active_tint)); // theme wash fill
        bgActive.setStroke((int)(1 * dp), colorActive);                 // accent border

        android.graphics.drawable.GradientDrawable bgInactive = new android.graphics.drawable.GradientDrawable(); // (unused local, kept from original) unselected tab background template
        bgInactive.setCornerRadius(4 * dp);                             // rounded tab corners
        bgInactive.setColor(android.graphics.Color.TRANSPARENT);        // transparent fill

        /* Spacer at start */
        android.widget.Space startSpacer = new android.widget.Space(Main); // flexible spacer before the first tab
        startSpacer.setLayoutParams(new android.widget.LinearLayout.LayoutParams(0,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); // equal-weight flexible space
        tabRow.addView(startSpacer);                                    // add leading spacer

        TextView[] tabs = new TextView[CAT_Info.size()];               // one tab view per category, for later repainting

        for (int i = 0; i < CAT_Info.size(); i++) {                     // walk every category
            final int idx  = i;                                          // effectively-final index for the click lambda
            CategoryInfo cat = CAT_Info.get(i);                          // this category's metadata

            TextView tab = new TextView(Main);                          // this category's tab button
            android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);  // wrap-content tab size
            lp.setMarginEnd(gap);                                        // gap after this tab
            tab.setLayoutParams(lp);                                     // apply layout params
            tab.setPadding(padH, padV, padH, padV);                     // apply tab padding
            tab.setText(cat.title());                                    // set the tab label
            tab.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10); // tab text size, sp
            tab.setLetterSpacing(0.08f);                                 // slight letter spacing for tab style
            tab.setTypeface(null, android.graphics.Typeface.BOLD);      // bold tab label
            tab.setClickable(true);                                      // make tab tappable
            tab.setFocusable(true);                                      // allow tab to receive focus

            /* Initial state - reflects whichever tab is actually active */
            if (i == _activeTab) {                                        // this tab starts selected
                android.graphics.drawable.GradientDrawable a = new android.graphics.drawable.GradientDrawable(); // selected background
                a.setCornerRadius(4 * dp);                                 // rounded tab corners
                a.setColor(ThemeManager.getColor(Main, R.color.tab_active_tint)); // theme wash fill
                a.setStroke((int)(1 * dp), colorActive);                  // accent border
                tab.setBackground(a);                                      // apply selected background
                tab.setTextColor(colorActive);                             // apply selected text color
            } else {                                                       // this tab starts unselected
                android.graphics.drawable.GradientDrawable n = new android.graphics.drawable.GradientDrawable(); // unselected background
                n.setCornerRadius(4 * dp);                                 // rounded tab corners
                n.setColor(android.graphics.Color.TRANSPARENT);           // transparent fill
                tab.setBackground(n);                                      // apply unselected background
                tab.setTextColor(colorInactive);                           // apply unselected text color
            }

            tab.setOnClickListener(v -> {                                 // tapping a tab switches the active section
                /* Recompute fresh each tap so a theme change since setup is honoured */
                int active   = ThemeManager.getColor(Main, R.color.skbar_settings_title); // fresh selected color
                int inactive = ThemeManager.getColor(Main, R.color.skbar_upper_text);     // fresh unselected color
                int activeBg = ThemeManager.getColor(Main, R.color.tab_active_tint);      // fresh selected background color

                /* Update tab visuals */
                for (int j = 0; j < tabs.length; j++) {                    // walk every tab
                    boolean sel = (j == idx);                              // whether this tab is the newly-tapped one
                    android.graphics.drawable.GradientDrawable bg =
                            new android.graphics.drawable.GradientDrawable(); // this tab's repainted background
                    bg.setCornerRadius(4 * dp);                            // rounded tab corners
                    bg.setColor(sel ? activeBg : android.graphics.Color.TRANSPARENT); // filled if selected, transparent otherwise
                    if (sel) bg.setStroke((int)(1 * dp), active);         // accent border only when selected
                    tabs[j].setBackground(bg);                            // apply the repainted background
                    tabs[j].setTextColor(sel ? active : inactive);        // apply the matching text color
                }
                /* Show only the selected section, hide rest */
                _activeTab = idx;                                         // commit the new active tab index
                _applyCategoryTabVisibility();                            // show/hide sections to match
            });

            tabs[i] = tab;                                                // remember this tab for later repainting
            tabRow.addView(tab);                                          // add tab to the tab bar
        }

        /* Spacer at end */
        android.widget.Space endSpacer = new android.widget.Space(Main); // flexible spacer after the last tab
        endSpacer.setLayoutParams(new android.widget.LinearLayout.LayoutParams(0,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));  // equal-weight flexible space
        tabRow.addView(endSpacer);                                       // add trailing spacer

        _applyCategoryTabVisibility();                                   // apply initial section visibility
    }

    /**
     * Re-tints every category tab to the active theme, using _activeTab to
     * know which is selected.
     *
     * @returns void — retints every tab as a side effect.
     */
    private void _refreshCategoryTabColors() {                     // re-tints tab bar to active theme
        android.widget.LinearLayout tabRow = Main.findViewById(R.id.settings_tab_row); // tab bar container
        if (tabRow == null) return;                                    // no tab bar in this layout

        float dp = Main.getResources().getDisplayMetrics().density;    // density for dp-to-px conversions
        int colorActive   = ThemeManager.getColor(Main, R.color.skbar_settings_title); // selected-tab color
        int colorInactive = ThemeManager.getColor(Main, R.color.skbar_upper_text); // unselected-tab color
        int activeBg      = ThemeManager.getColor(Main, R.color.tab_active_tint); // selected-tab background color

        int tabIndex = 0;                                                // running index skipping the leading spacer
        for (int i = 0; i < tabRow.getChildCount(); i++) {               // walk every child of the tab row
            View child = tabRow.getChildAt(i);                           // this child view
            if (!(child instanceof TextView)) continue; // skip start/end Space
            boolean sel = (tabIndex == _activeTab);                      // whether this tab is currently selected
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable(); // this tab's repainted background
            bg.setCornerRadius(4 * dp);                                   // rounded tab corners
            bg.setColor(sel ? activeBg : android.graphics.Color.TRANSPARENT); // filled if selected, transparent otherwise
            if (sel) bg.setStroke((int)(1 * dp), colorActive);           // accent border only when selected
            child.setBackground(bg);                                     // apply the repainted background
            ((TextView) child).setTextColor(sel ? colorActive : colorInactive); // apply the matching text color
            tabIndex++;                                                   // advance the tab-only index
        }
    }

    /**
     * Shows only the active tab's category section; hides the rest,
     * crossfading between them.
     *
     * @returns void — updates every section's visibility as a side effect.
     */
    private void _applyCategoryTabVisibility() {                  // shows only the active tab's section
        for (CategoryInfo cat : CAT_Info) {                            // walk every category
            ViewGroup container = CAT_ContainerById[cat.id()];          // this category's row container
            if (container == null) continue;                           // no container, nothing to show/hide
            /* container's parent is the inflated item_settings_category section */
            android.view.View section = (android.view.View) container.getParent(); // the whole inflated section
            if (section == null) continue;                              // detached, nothing to do
            boolean show = (CAT_Info.indexOf(cat) == _activeTab);       // whether this is the currently active tab
            _crossfadeSectionVisibility(section, show);                 // fade this section in/out accordingly
        }
    }

    /**
     * Crossfades one category section between GONE and VISIBLE instead of
     * an instant cut. The outgoing and incoming sections fade
     * concurrently (each on its own ViewPropertyAnimator), so it reads as
     * a single crossfade rather than two separate pops.
     *
     * @param section The section view to fade.
     * @param show    True to fade in (VISIBLE), false to fade out (GONE).
     * @returns void — starts an animation as a side effect.
     */
    private void _crossfadeSectionVisibility(View section, boolean show) { // fades a section between GONE/VISIBLE
        section.animate().cancel();                                     // cancel any in-flight fade on this section
        final int duration = 180;                                        // fade duration, ms

        if (show) {                                                       // fading this section in
            section.setAlpha(0f);                                         // start transparent
            section.setVisibility(View.VISIBLE);                          // make visible before animating
            section.animate().alpha(1f).setDuration(duration).start();   // fade in
        } else {                                                          // fading this section out
            section.animate()
                    .alpha(0f)                                             // fade to transparent
                    .setDuration(duration)                                 // over the fade duration
                    .withEndAction(() -> {                                 // once fully faded out
                        section.setVisibility(View.GONE);                  // collapse layout space
                        section.setAlpha(1f);                              // reset alpha for next time it's shown
                    })
                    .start();                                              // begin the fade-out
        }
    }

    /**
     * Resolves a view by its resource id name (string lookup, for ids
     * only known by name at this call site).
     *
     * @param idName Resource id name to resolve (e.g. "cat_sections_root").
     * @returns The resolved view.
     */
    private ViewGroup _findContainer(String idName) {               // resolves a view by resource id name
        int id = Main.getResources().getIdentifier(idName, "id", Main.getPackageName()); // resolve the numeric id from its name
        return Main.findViewById(id);                                  // find and return the view
    }

    // --------------------------------------------------------
    // Theme re-tinting helpers (shared by every row type)
    // --------------------------------------------------------
    /**
     * Re-applies the active theme's accent colors to one row's chrome
     * (label, value, chevron, steppers, switch track) WITHOUT touching
     * its current value/selection state. Called once at row-build time
     * and again by applyTheme() after a live theme switch.
     *
     * @param rv The row's view bundle to retint.
     * @returns void — retints the row's chrome as a side effect.
     */
    private void _tintRowChrome(RowViews rv) {                     // re-applies theme colors to one row's widgets
        if (rv == null) return;                                        // nothing to tint
        int labelColor = ThemeManager.getColor(Main, R.color.skbar_upper_text); // theme-resolved label color
        int accent     = ThemeManager.getColor(Main, R.color.skbar_settings_title); // theme-resolved accent color
        int valueColor = ThemeManager.getColor(Main, R.color.text_default); // theme-resolved value text color

        if (rv.label   != null) rv.label.setTextColor(labelColor);     // retint label
        if (rv.value   != null) {                                       // row has a value/option text view
            rv.value.setTextColor(valueColor);                          // retint value text
            android.graphics.drawable.Drawable valueBg = rv.value.getBackground(); // value chip's background, if any
            if (valueBg instanceof android.graphics.drawable.GradientDrawable) { // chip has a rounded background
                ((android.graphics.drawable.GradientDrawable) valueBg.mutate())
                        .setStroke((int) (1 * Main.getResources().getDisplayMetrics().density),
                                ThemeManager.getColor(Main, R.color.skbar_track_color)); // retint chip border
            }
        }
        if (rv.chevron != null) rv.chevron.setTextColor(accent);       // retint chevron
        if (rv.stepMinus instanceof TextView) ((TextView) rv.stepMinus).setTextColor(accent); // retint minus stepper glyph
        if (rv.stepPlus  instanceof TextView) ((TextView) rv.stepPlus).setTextColor(accent); // retint plus stepper glyph
        if (rv.checkBox  != null) _tintSwitchTrack(rv.checkBox);       // retint switch track, if a switch row
        if (rv.divider   != null) rv.divider.setBackgroundColor(
                ThemeManager.getColor(Main, R.color.skbar_line_between)); // retint the row's top divider
        if (rv.optionsContainer != null) rv.optionsContainer.setBackgroundColor(
                ThemeManager.getColor(Main, R.color.skbar_whole_settings)); // retint the (unused) options container placeholder
        if (rv.seekBar   != null) {                                     // row has a bar slider
            rv.seekBar.setTrackColor(ThemeManager.getColor(Main, R.color.skbar_track_color)); // retint the empty track
            rv.seekBar.setSecondTrackColor(ThemeManager.getColor(Main, R.color.skbar_second_track_color)); // retint the filled track
            rv.seekBar.setThumbColor(valueColor);                        // retint the thumb
        }
    }

    /**
     * Re-tints a SwitchCompat row's ON/OFF track to the active theme via
     * tint, leaving its shape alone.
     *
     * @param cb The switch/checkbox widget to retint.
     * @returns void — updates the switch's track tint as a side effect.
     */
    private void _tintSwitchTrack(android.widget.CompoundButton cb) { // retints a SwitchCompat's track colors
        if (!(cb instanceof SwitchCompat)) return;                     // only SwitchCompat has a track to retint
        SwitchCompat sw = (SwitchCompat) cb;                            // cast to the concrete switch type

        int[][] states = new int[][]{                                  // checked/unchecked state specs
                new int[]{android.R.attr.state_checked},
                new int[]{}
        };
        int[] colors = new int[]{                                       // corresponding colors for each state
                ThemeManager.getColor(Main, R.color.skbar_settings_title), // checked track color
                ThemeManager.getColor(Main, R.color.skbar_track_color)     // unchecked track color
        };
        sw.setTrackTintList(new android.content.res.ColorStateList(states, colors)); // apply the state-based tint list
        sw.setTrackTintMode(android.graphics.PorterDuff.Mode.SRC_IN);   // blend mode for the tint
    }

    /**
     * TYPE_TIME / TYPE_DELAY / TYPE_INCREMENTAL / TYPE_BRIGHTNESS row.
     * Name on the left, − / value / + steppers for exact ±1 nudges, a
     * clean BubbleSeekBar fill underneath for broad drags - no
     * numbers/bubble on the bar itself. Steppers dim out (disabled) at
     * the first/last value.
     *
     * @param inflater Layout inflater bound to the activity.
     * @param parent   Category container this row belongs to.
     * @param id       Arduino EEPROM setting id.
     * @param s        This setting's metadata.
     * @returns The built row view.
     */
    private View _buildBarRow(LayoutInflater inflater, ViewGroup parent, int id, SettingInfo s) { // builds a numeric bar-slider row
        View row = inflater.inflate(R.layout.item_setting_bar, parent, false); // inflate the bar-row template

        TextView label     = row.findViewById(R.id.row_label);        // row's label text view
        TextView value     = row.findViewById(R.id.row_value);        // row's numeric value chip
        BubbleSeekBar bar  = row.findViewById(R.id.row_seekbar);       // row's slider widget
        View stepMinus     = row.findViewById(R.id.row_step_minus);    // decrement stepper button
        View stepPlus      = row.findViewById(R.id.row_step_plus);     // increment stepper button
        View divider       = row.findViewById(R.id.row_divider);       // row's top divider

        label.setText(s.description());                                 // set the row's label text

        int max = _effectiveMax(s);                                     // real upper bound for this setting
        int clampedMax = Math.max(max, s.minValue() + 1);               // BubbleSeekBar needs a nonzero range
        int range = clampedMax - s.minValue();                          // total value span for this row

        BubbleConfigBuilder cfg = bar.getConfigBuilder().min(s.minValue()).max(clampedMax)
                .progress(s.currentValue());                             // configure the slider's range and initial value
        // Tiny ranges (e.g. the 1-10 BR/CL INCREMENTAL settings) get
        // per-value snap-stepping plus visible dot marks, so a drag lands
        // crisply on one of the handful of valid values and you can see
        // exactly where each one sits. Left as a plain continuous fill bar
        // above the threshold - forcing a section per unit across a wide
        // range (e.g. 0-180s) would turn quick coarse positioning into a
        // fiddly notched drag (and 180 dots into visual noise), fighting the
        // bar's "broad strokes, steppers do exact values" role (see the
        // class doc above).
        if (range <= _TINY_BAR_RANGE_THRESHOLD) {                       // this row qualifies for snap-stepping
            // showSectionMark() draws its dots in mTrackColor/mSecondTrackColor
            // (BubbleSeekBar.java), so they pick up whatever _tintRowChrome()
            // sets below without any extra color config here.
            //
            // thumbRadiusOnDragging also doubles as the section-mark dot
            // radius in BubbleSeekBar's draw code (dotRadius = (thumbRadius
            // OnDragging - 2dp) / 2), and the marks are drawn UNDER the
            // track/second-track line, not over it - at this row template's
            // default 6dp (dot diameter 4dp) that's smaller than the 5dp
            // track stroke, so the line fully painted over the dots and
            // they never showed. Bumping it just for these tiny-range rows
            // makes the dots big enough to poke out past the line.
            cfg.sectionCount(range).seekStepSection().showSectionMark()
                    .thumbRadiusOnDragging(_TINY_BAR_MARK_THUMB_RADIUS_DP); // enlarge thumb so section-mark dots are visible
        }
        cfg.build();                                                     // finalize the slider configuration

        RowViews rv = new RowViews();                                   // this row's view bundle
        rv.type = s.type();                                              // remember the row type
        rv.label = label;                                                // stash label reference
        rv.value = value;                                                // stash value reference
        rv.seekBar = bar;                                                // stash slider reference
        rv.stepMinus = stepMinus;                                        // stash minus stepper reference
        rv.stepPlus = stepPlus;                                          // stash plus stepper reference
        rv.divider = divider;                                            // stash divider reference
        SET_Rows[id] = rv;                                                // register this row bundle by setting id
        _tintRowChrome(rv);                                               // apply initial theme colors

        _updateBarValueLabel(id, s.currentValue());                     // sync the value label/steppers to the current value

        bar.setOnProgressChangedListener(new BubbleSeekBar.OnProgressChangedListenerAdapter() { // handles drag/live updates
            @Override
            public void onProgressChanged(BubbleSeekBar b, int progress, float pf, boolean fromUser) { // fired on every progress change
                SettingInfo si = _byId(id);                               // this setting's current metadata
                if (progress < si.minValue()) {                          // guard against a below-minimum drag
                    b.setProgress(si.minValue());                         // clamp the slider itself
                    progress = si.minValue();                             // clamp the local value too
                }
                _updateBarValueLabel(id, progress);                       // live-update the label while dragging
            }

            @Override
            public void getProgressOnActionUp(BubbleSeekBar b, int progress, float pf) { // fired once the drag is released
                SettingInfo si = _byId(id);                               // this setting's current metadata
                if (progress < si.minValue()) {                          // guard against a below-minimum release
                    b.setProgress(si.minValue());                         // clamp the slider itself
                    progress = si.minValue();                             // clamp the local value too
                }
                _commitBarValue(id, progress);                            // commit and send the released value
            }
        });

        stepMinus.setOnClickListener(v -> _stepBarValue(id, -1));       // tapping minus nudges the value down by 1
        stepPlus.setOnClickListener(v -> _stepBarValue(id, 1));         // tapping plus nudges the value up by 1

        return row;                                                      // return the finished row view
    }

    /**
     * Real upper bound for a bar setting: maxValue(), or
     * options.length-1 when options-driven.
     *
     * @param s The setting to resolve.
     * @returns The effective maximum value.
     */
    private int _effectiveMax(SettingInfo s) {                     // resolves real upper bound for a bar setting
        return (s.maxValue() == 0 && s.options() != null && s.options().length > 0)
                ? s.options().length - 1                                 // options-driven: real max is the last option index
                : s.maxValue();                                          // otherwise use the declared maximum
    }

    /**
     * Nudges a bar setting one step down (-1) or up (+1), clamped to its
     * range.
     *
     * @param id        Arduino EEPROM setting id.
     * @param direction -1 to decrement, +1 to increment.
     * @returns void — updates the slider and commits the new value if in range.
     */
    private void _stepBarValue(int id, int direction) {             // nudges a bar value by ±1, clamped
        RowViews rv = SET_Rows[id];                                     // this row's view bundle
        SettingInfo si = _byId(id);                                     // this setting's current metadata
        int max = Math.max(_effectiveMax(si), si.minValue() + 1);       // effective upper bound

        int next = rv.seekBar.getProgress() + direction;                // requested next value
        if (next < si.minValue() || next > max) return; // already at an edge

        rv.seekBar.setProgress(next);                                    // move the slider to the new value
        _commitBarValue(id, next);                                       // commit and send the new value
    }

    /**
     * Applies a new bar value: stores it, refreshes the label/steppers,
     * and sends it over UDP.
     *
     * @param id       Arduino EEPROM setting id.
     * @param progress New value to commit.
     * @returns void — updates state, UI, and sends the change.
     */
    private void _commitBarValue(int id, int progress) {           // stores, labels, and sends a new bar value
        SettingInfo si = _byId(id);                                     // this setting's current metadata
        si.setCurrentValue(progress);                                    // commit the new value
        _updateBarValueLabel(id, progress);                              // refresh the label/steppers

        String valueText = _formatBarValue(si, progress);               // formatted value with its unit
        String warning = "";                                            // added when the value needs a stronger supply
        if (id == 46 && progress > si.defaultValue()) warning = "\n5 V supply may drop above " + si.defaultValue(); // HeartBeat hangs on the 5 V converter
        if (id == 47 && progress > si.defaultValue()) warning = "\n12 V supply load rises above " + si.defaultValue(); // the 12 V strips
        Main._Toast(si.description() + " > " + valueText + warning);    // confirm via toast
        Main._Console(false, "►►",
                "SETTING {{#C}" + si.description()
                + "{##}} > {{#Y}" + valueText + "{##}}");                // log to the app console

        DATAs.sendSetting(id, SET_Info, SET_TOTAL);                     // send the new value to the Arduino
    }

    /**
     * Formats a bar-type value with the unit that matches its TYPE.
     *
     * @param s     The setting whose type determines the unit.
     * @param value Value to format.
     * @returns The formatted value string.
     */
    private String _formatBarValue(SettingInfo s, int value) {     // formats a bar value with its unit
        switch (s.type()) {                                             // pick the unit suffix by setting type
            case SettingInfo.TYPE_TIME_MS: return value + " ms";
            case SettingInfo.TYPE_TIME_S:  return value + " s";
            case SettingInfo.TYPE_TIME_M:  return value + " m";
            default:                     return String.valueOf(value); // INCREMENTAL / BRIGHTNESS
        }
    }

    /**
     * Refreshes a bar row's value label and the enabled/dim state of its
     * ± steppers.
     *
     * @param id       Arduino EEPROM setting id.
     * @param progress Current value to display.
     * @returns void — updates the row's value label and stepper states.
     */
    private void _updateBarValueLabel(int id, int progress) {      // refreshes bar row's value label/steppers
        SettingInfo s = _byId(id);                                      // this setting's current metadata
        RowViews rv = SET_Rows[id];                                     // this row's view bundle
        if (rv == null || rv.value == null) return;                     // row not built yet

        String newText = _formatBarValue(s, progress);                  // newly formatted value text
        boolean changed = !newText.equals(rv.value.getText().toString()); // whether the displayed text actually changes
        rv.value.setText(newText);                                       // apply the new value text
        if (changed) _pulseValueChip(rv.value);                         // pulse feedback only on a real change

        if (rv.stepMinus == null || rv.stepPlus == null) return;        // no steppers to update (shouldn't happen for bar rows)
        int max = Math.max(_effectiveMax(s), s.minValue() + 1);         // effective upper bound
        boolean canDec = progress > s.minValue();                       // whether decrementing is still valid
        boolean canInc = progress < max;                                 // whether incrementing is still valid
        rv.stepMinus.setEnabled(canDec);                                 // enable/disable minus stepper
        rv.stepPlus.setEnabled(canInc);                                  // enable/disable plus stepper
        rv.stepMinus.setAlpha(canDec ? 1f : 0.3f);                      // dim minus stepper at the floor
        rv.stepPlus.setAlpha(canInc ? 1f : 0.3f);                       // dim plus stepper at the ceiling
    }

    /**
     * Tiny scale-pulse on a value chip whenever its number actually
     * changes — a cheap "live" cue for bar-row values updated via drag,
     * steppers, or an incoming UDP status packet.
     *
     * @param chip The value chip view to pulse.
     * @returns void — starts an animation as a side effect.
     */
    private void _pulseValueChip(View chip) {                       // scale-pulse feedback on a changed value chip
        chip.animate().cancel();                                        // cancel any in-flight pulse
        chip.setScaleX(1f);                                              // reset scale before pulsing
        chip.setScaleY(1f);                                              // reset scale before pulsing
        chip.animate()
                .scaleX(1.15f).scaleY(1.15f)                             // scale up briefly
                .setDuration(70)                                          // over 70ms
                .withEndAction(() -> chip.animate()                     // then scale back down
                        .scaleX(1f).scaleY(1f)
                        .setDuration(90)
                        .start())
                .start();                                                 // begin the scale-up phase
    }

    /**
     * TYPE_SWITCH row. Name on the left, checkbox on the right.
     *
     * @param inflater Layout inflater bound to the activity.
     * @param parent   Category container this row belongs to.
     * @param id       Arduino EEPROM setting id.
     * @param s        This setting's metadata.
     * @returns The built row view.
     */
    private View _buildSwitchRow(LayoutInflater inflater, ViewGroup parent, int id, SettingInfo s) { // builds an ON/OFF switch row
        View row = inflater.inflate(R.layout.item_setting_switch, parent, false); // inflate the switch-row template

        TextView label = row.findViewById(R.id.row_label);              // row's label text view
        android.widget.CompoundButton cb = row.findViewById(R.id.row_checkbox); // row's switch widget
        View divider = row.findViewById(R.id.row_divider);              // row's top divider

        label.setText(s.description());                                  // set the row's label text

        RowViews rv = new RowViews();                                    // this row's view bundle
        rv.type = s.type();                                               // remember the row type
        rv.label = label;                                                 // stash label reference
        rv.checkBox = cb;                                                 // stash switch reference
        rv.divider = divider;                                             // stash divider reference
        SET_Rows[id] = rv;                                                 // register this row bundle by setting id
        _tintRowChrome(rv);                                                // apply initial theme colors

        cb.setChecked(s.currentValue() == 1);                            // set initial checked state from the current value

        cb.setOnCheckedChangeListener((buttonView, isChecked) -> {       // handles user toggling the switch
            if (rv.suppressSwitchEvent) return;                          // ignore programmatic setChecked() calls

            int value = isChecked ? 1 : 0;                                 // new numeric value from the toggle
            _byId(id).setCurrentValue(value);                             // commit the new value

            String state = isChecked ? "ON" : "OFF";                     // display state text
            Main._Toast(s.description() + " > " + state);                // confirm via toast
            Main._Console(false, "►►",
                    "SETTING {{#C}" + s.description()
                    + "{##}} > {" + (isChecked ? "{#G}ON{##}" : "{#R}OFF{##}") + "}"); // log to the app console

            DATAs.sendSetting(id, SET_Info, SET_TOTAL);                   // send the new value to the Arduino
        });

        return row;                                                        // return the finished row view
    }

    /**
     * TYPE_SELECTABLE with &lt;=5 options — inline chip row instead of
     * accordion. Reuses item_setting_selectable for the label; hides
     * chevron + value text; appends a HorizontalScrollView chip row into
     * the parent container.
     *
     * @param inflater  Layout inflater bound to the activity.
     * @param container Category container (chip row appended here after the header row).
     * @param id        Arduino EEPROM setting id.
     * @param s         This setting's metadata.
     * @returns The built header row view (the chip row itself is appended asynchronously).
     */
    private View _buildChipSelectableRow(LayoutInflater inflater, ViewGroup container,
                                          int id, SettingInfo s) {   // builds inline chip-row for <=5 options
        View row = inflater.inflate(R.layout.item_setting_selectable, container, false); // inflate the selectable-row template

        TextView label      = row.findViewById(R.id.row_label);        // row's label text view
        TextView optionText = row.findViewById(R.id.row_option_value); // row's option-value text (hidden for chip rows)
        TextView chevron    = row.findViewById(R.id.row_chevron);      // row's dropdown chevron (hidden for chip rows)
        View header         = row.findViewById(R.id.row_header);       // row's tappable header
        ViewGroup optionsBox= row.findViewById(R.id.row_options_container); // unused placeholder container from the shared template
        View divider        = row.findViewById(R.id.row_divider);      // row's top divider

        label.setText(s.description());                                  // set the row's label text
        optionText.setVisibility(View.GONE); // chips replace the value text
        chevron.setVisibility(View.GONE);    // no accordion indicator needed
        header.setClickable(false);          // header is label-only, not a toggle

        // Build chip row (appended programmatically to container after header row)
        float dp    = Main.getResources().getDisplayMetrics().density; // density for dp-to-px conversions
        int padH    = (int)(12 * dp);                                   // chip horizontal padding, px
        int padV    = (int)( 6 * dp);                                   // chip vertical padding, px
        int cornerR = (int)(16 * dp);                                   // chip corner radius, px
        int margin  = (int)( 3 * dp);                                   // gap between chips, px

        int selBg   = ThemeManager.getColor(Main, R.color.tab_active_tint); // selected chip fill color
        int selText = ThemeManager.getColor(Main, R.color.skbar_settings_title); // selected chip text color
        int defText = ThemeManager.getColor(Main, R.color.skbar_section_text_color); // unselected chip text color
        int defBg   = android.graphics.Color.TRANSPARENT;               // unselected chip fill color

        android.widget.HorizontalScrollView scroll =
                new android.widget.HorizontalScrollView(Main);          // horizontally scrolling chip row container
        scroll.setHorizontalScrollBarEnabled(false);                     // hide the scrollbar
        android.widget.LinearLayout.LayoutParams scrollLp =
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        scrollLp.setMargins(0, 0, 0, (int)(4 * dp));                    // bottom margin below the chip row
        scroll.setLayoutParams(scrollLp);                                 // apply layout params

        android.widget.LinearLayout chipRow = new android.widget.LinearLayout(Main); // horizontal container for the chips themselves
        chipRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);  // lay chips side by side
        chipRow.setPadding((int)(8 * dp), (int)(2 * dp), (int)(8 * dp), (int)(3 * dp)); // chip row inner padding
        scroll.addView(chipRow);                                          // place chip row inside the scroll wrapper

        RowViews rv = new RowViews();                                    // this row's view bundle
        rv.type = s.type();                                               // remember the row type
        rv.label = label;                                                 // stash label reference
        rv.value = optionText;          // kept (not shown) so _updateSelectableDisplay doesn't NPE
        rv.header = header;                                                // stash header reference
        rv.chevron = chevron;                                              // stash chevron reference (hidden)
        rv.optionsContainer = optionsBox;                                  // stash unused placeholder reference
        rv.divider = divider;                                              // stash divider reference

        String[] options = s.options();                                   // this setting's named options
        rv.optionViews = new android.widget.TextView[options.length];    // one chip view per option, for later highlighting

        for (int i = 0; i < options.length; i++) {                        // walk every option
            android.widget.TextView chip = new android.widget.TextView(Main); // this option's chip view
            chip.setText(options[i]);                                      // set the chip label
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11); // chip text size, sp
            chip.setAllCaps(true);                                         // force uppercase display
            chip.setTypeface(null, android.graphics.Typeface.BOLD);       // bold chip label
            chip.setPadding(padH, padV, padH, padV + (int)(2 * dp));      // chip inner padding, slightly taller at the bottom

            boolean selected = (i == s.currentValue());                    // whether this chip is the currently selected option
            chip.setTextColor(selected ? selText : defText);               // apply selected/unselected text color

            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();      // this chip's background drawable
            bg.setCornerRadius(cornerR);                                    // fully rounded chip corners
            bg.setColor(selected ? selBg : defBg);                          // filled if selected, transparent otherwise
            bg.setStroke((int)(1 * dp),
                    ThemeManager.getColor(Main, R.color.skbar_track_color)); // subtle themed border
            chip.setBackground(bg);                                         // apply the chip background

            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT); // wrap-content chip size
            lp.setMargins(margin, 0, margin, 0);                             // horizontal gap around each chip
            chip.setLayoutParams(lp);                                        // apply layout params

            rv.optionViews[i] = chip;                                       // remember this chip for later highlighting
            chipRow.addView(chip);                                          // add chip to the chip row

            final int optIdx = i;                                           // effectively-final option index for the click lambda
            chip.setOnClickListener(v -> _selectOption(id, optIdx));       // tapping a chip selects that option
        }

        SET_Rows[id] = rv;                                                  // register this row bundle by setting id
        _tintRowChrome(rv);                                                 // apply initial theme colors

        // Attach the chip scroll to the category container right after this row
        // (posted so the row is added first)
        final android.widget.HorizontalScrollView finalScroll = scroll;    // effectively-final reference for the posted lambda
        container.post(() -> {                                             // defer until the header row has actually been added
            int rowPos = container.indexOfChild(row);                      // find the header row's position
            if (rowPos >= 0) container.addView(finalScroll, rowPos + 1);   // insert the chip row directly after it
        });

        return row;                                                         // return the header row view
    }

    // ========================================================
    // TYPE_SELECTABLE options popup — centred modal
    // ========================================================
    private android.widget.PopupWindow _optionsPopup;                 // currently-open options popup (selectable rows only), dismissed on outside tap or selection

    /**
     * TYPE_SELECTABLE with &gt;5 options. Tapping the header opens a
     * centred modal listing every named option (see
     * _showOptionsPopup()) instead of the old inline accordion.
     *
     * @param inflater Layout inflater bound to the activity.
     * @param parent   Category container this row belongs to.
     * @param id       Arduino EEPROM setting id.
     * @param s        This setting's metadata.
     * @returns The built row view.
     */
    private View _buildSelectableRow(LayoutInflater inflater, ViewGroup parent, int id, SettingInfo s) { // builds dropdown-style selectable row (>5 options)
        View row = inflater.inflate(R.layout.item_setting_selectable, parent, false); // inflate the selectable-row template

        TextView label       = row.findViewById(R.id.row_label);        // row's label text view
        TextView optionText  = row.findViewById(R.id.row_option_value); // row's current-option value text
        TextView chevron     = row.findViewById(R.id.row_chevron);      // row's dropdown chevron indicator
        View header          = row.findViewById(R.id.row_header);       // row's tappable header
        ViewGroup optionsBox = row.findViewById(R.id.row_options_container); // unused placeholder container from the shared template
        View divider         = row.findViewById(R.id.row_divider);      // row's top divider

        label.setText(s.description());                                   // set the row's label text

        RowViews rv = new RowViews();                                     // this row's view bundle
        rv.type = s.type();                                                // remember the row type
        rv.label = label;                                                  // stash label reference
        rv.value = optionText;                                             // stash value-text reference
        rv.header = header;                                                // stash header reference
        rv.chevron = chevron;                                              // stash chevron reference
        rv.optionsContainer = optionsBox;                                  // stash unused placeholder reference
        rv.divider = divider;                                              // stash divider reference
        SET_Rows[id] = rv;                                                  // register this row bundle by setting id
        _tintRowChrome(rv);                                                 // apply initial theme colors

        _updateSelectableDisplay(id);                                      // sync the header's value text to the current option

        header.setOnClickListener(v -> _showOptionsPopup(id));            // tapping the header opens the options popup

        return row;                                                         // return the finished row view
    }

    /**
     * Opens the centred-modal options popup for setting id: a dimmed
     * overlay behind a titled card listing every named option. Tapping an
     * option applies it via _selectOption() and dismisses; tapping
     * outside the card dismisses with no change made.
     *
     * @param id Setting id whose options are listed.
     * @returns void — displays the options popup as a side effect.
     */
    private void _showOptionsPopup(int id) {                          // opens centred modal option list for a setting
        if (_optionsPopup != null && _optionsPopup.isShowing()) _optionsPopup.dismiss(); // dismiss any already-open popup first

        SettingInfo s = _byId(id);                                         // this setting's current metadata
        String[] options = s.options();                                    // this setting's named options
        int val = s.currentValue();                                        // currently selected option index

        int width = _optPx(300);                                           // fixed popup card width, px
        android.widget.LinearLayout list = _optList();                    // vertical container for option rows
        View selectedRow = null;                                            // the row for the current value, for auto-scroll

        for (int i = 0; i < options.length; i++) {                         // walk every option
            final int optionIndex = i;                                      // effectively-final index for the click lambda
            boolean selected = (i == val);                                  // whether this row is the current selection

            android.widget.LinearLayout row = new android.widget.LinearLayout(Main); // this option's row container
            row.setOrientation(android.widget.LinearLayout.HORIZONTAL);    // lay label and dot side by side
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);          // vertically center row content
            row.setPadding(_optPx(16), _optPx(8), _optPx(16), _optPx(8));  // row inner padding
            row.setBackground(_optRipple(new android.graphics.drawable.ColorDrawable(0))); // rippled transparent background for tap feedback

            TextView txt = _optLabel(options[i], selected, 13, android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL); // option label text
            android.widget.LinearLayout.LayoutParams tlp = new android.widget.LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);           // fills remaining row space

            TextView dot = _optLabel("●", true, 11, android.view.Gravity.CENTER); // selection indicator dot
            dot.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);   // only show the dot on the selected row
            dot.setWidth(_optPx(16));                                      // fixed dot column width

            row.addView(txt, tlp);                                          // add label to the row
            row.addView(dot);                                               // add selection dot to the row
            row.setOnClickListener(v -> _optPick(id, optionIndex));        // tapping the row picks this option
            list.addView(row);                                              // add the row to the option list
            if (selected) selectedRow = row;                                // remember the selected row for auto-scroll

            if (i < options.length - 1) _optAddDivider(list);              // divider between rows, not after the last one
        }

        android.widget.LinearLayout card = _optList();                    // outer card container (title + scrollable list)
        card.setBackground(_optPanelBg(16));                                // rounded, stroked card background
        _optAddTitle(card, s.description());                                // add the popup title strip
        android.widget.ScrollView scroll = _optScroll(list, width, 380);   // height-capped scroll wrapper for the list
        card.addView(scroll);                                               // add the scrollable list to the card

        _optShowOverlay(card, width);                                       // show the card over a dimmed overlay
        _optScrollToRow(scroll, selectedRow);                               // scroll to reveal the current selection
    }

    // --------------------------------------------------------
    // Options popup — shared helpers
    // --------------------------------------------------------
    /**
     * Converts dp to px for the current display.
     *
     * @param dp Value in dp.
     * @returns The equivalent value in px.
     */
    private int _optPx(float dp) {                                    // converts dp to px for the options popup
        return (int) (dp * Main.getResources().getDisplayMetrics().density); // scale by the display's density
    }

    /**
     * Returns the accent colour used for the currently-selected option.
     *
     * @returns The theme-resolved accent color.
     */
    private int _optAccent()  { return ThemeManager.getColor(Main, R.color.skbar_settings_title); } // resolves accent color for the options popup

    /**
     * Returns the normal (unselected) option text colour.
     *
     * @returns The theme-resolved unselected text color.
     */
    private int _optText()    { return ThemeManager.getColor(Main, R.color.skbar_section_text_color); } // resolves unselected option text color

    /**
     * Returns the popup panel background colour.
     *
     * @returns The theme-resolved panel background color.
     */
    private int _optPanel()   { return ThemeManager.getColor(Main, R.color.skbar_whole_settings); } // resolves options popup panel background color

    /**
     * Returns the popup panel border colour.
     *
     * @returns The theme-resolved panel border color.
     */
    private int _optStroke()  { return ThemeManager.getColor(Main, R.color.stroke_line_color); } // resolves options popup border color

    /**
     * Returns the thin separator colour used between rows.
     *
     * @returns The theme-resolved separator color.
     */
    private int _optLine()    { return ThemeManager.getColor(Main, R.color.skbar_line_between); } // resolves options popup separator color

    /**
     * Returns the popup title / header text colour.
     *
     * @returns The theme-resolved title text color.
     */
    private int _optTitle()   { return ThemeManager.getColor(Main, R.color.skbar_upper_text); } // resolves options popup title text color

    /**
     * Builds a rounded, stroked card background in the current theme.
     *
     * @param radiusDp Corner radius, dp.
     * @returns The built card background drawable.
     */
    private android.graphics.drawable.GradientDrawable _optPanelBg(float radiusDp) { // builds rounded stroked panel background drawable
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable(); // the card background drawable
        d.setColor(_optPanel());                                            // fill with the theme-resolved panel color
        d.setCornerRadius(_optPx(radiusDp));                                 // apply the rounded corner radius
        d.setStroke(_optPx(1), _optStroke());                               // apply the themed border
        return d;                                                            // return the finished drawable
    }

    /**
     * Wraps a drawable in a ripple so programmatic option rows still give
     * touch feedback. Falls back to the bare drawable below API 21.
     *
     * @param base The drawable to wrap.
     * @returns The ripple-wrapped drawable, or {@code base} on old APIs.
     */
    private android.graphics.drawable.Drawable _optRipple(android.graphics.drawable.Drawable base) { // wraps a drawable in a ripple effect
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) { // ripple requires API 21+
            return new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf((_optAccent() & 0x00FFFFFF) | 0x55000000),
                    base, null);                                             // build the ripple wrapper with a translucent accent tint
        }
        return base;                                                         // fall back to the bare drawable on old APIs
    }

    /**
     * Builds a plain option TextView in the shared option style.
     *
     * @param text     Option label text.
     * @param selected True to style as the currently-selected option.
     * @param sizeSp   Text size, sp.
     * @param gravity  Text gravity.
     * @returns The built text view.
     */
    private TextView _optLabel(String text, boolean selected, float sizeSp, int gravity) { // builds one styled option text label
        TextView t = new TextView(Main);                                     // the option label text view
        t.setText(text);                                                      // set the label text
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sizeSp);     // apply the requested text size
        t.setMaxLines(1);                                                     // keep the label to one line
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);              // truncate overflow with an ellipsis
        t.setGravity(gravity);                                                // apply the requested gravity
        t.setTextColor(selected ? _optAccent() : _optText());               // accent color if selected, muted otherwise
        t.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);    // bold if selected, normal otherwise
        return t;                                                             // return the finished label
    }

    /**
     * Builds an empty vertical LinearLayout used as the option list /
     * card container.
     *
     * @returns The built empty container.
     */
    private android.widget.LinearLayout _optList() {                  // builds an empty vertical option list container
        android.widget.LinearLayout l = new android.widget.LinearLayout(Main); // the empty container
        l.setOrientation(android.widget.LinearLayout.VERTICAL);              // stack children vertically
        return l;                                                             // return the empty container
    }

    /**
     * Inserts a thin 1dp separator between two option rows (not after
     * the last one), tinted to the accent colour at low opacity.
     *
     * @param list The option list to insert a divider into.
     * @returns void — appends a divider view to {@code list}.
     */
    private void _optAddDivider(android.widget.LinearLayout list) { // inserts a thin separator between option rows
        View divider = new View(Main);                                       // the divider view
        divider.setBackgroundColor((_optAccent() & 0x00FFFFFF) | 0x40000000); // accent color at low opacity
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, _optPx(1));            // full width, 1dp tall
        lp.setMargins(_optPx(16), 0, _optPx(16), 0);                        // horizontal inset matching row padding
        list.addView(divider, lp);                                            // add the divider to the list
    }

    /**
     * Puts the option list in a ScrollView capped at maxDp so long lists
     * (14+ effects) stay on screen.
     *
     * @param list    The option list view to wrap.
     * @param widthPx Measuring width; 0 = unbounded.
     * @param maxDp   Maximum scroll height, dp.
     * @returns The built ScrollView wrapping {@code list}.
     */
    private android.widget.ScrollView _optScroll(View list, int widthPx, float maxDp) { // wraps option list in a height-capped ScrollView
        int wSpec = widthPx > 0
                ? View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.AT_MOST)
                : View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED); // measure spec bounded or unbounded per widthPx
        list.measure(wSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)); // pre-measure the list to learn its natural height

        android.widget.ScrollView sv = new android.widget.ScrollView(Main); // the scroll wrapper
        sv.setVerticalScrollBarEnabled(false);                               // hide the scrollbar
        sv.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)); // place the list inside, full width

        int h = Math.min(list.getMeasuredHeight(), _optPx(maxDp));          // capped height: natural height or the max, whichever is smaller
        sv.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, h));                    // apply the capped height
        return sv;                                                            // return the finished scroll wrapper
    }

    /**
     * Centres the selected row in the scroll viewport as soon as the
     * popup has laid out, so a long options list opens already scrolled
     * to the current value instead of at the top.
     *
     * @param scroll      The option list's ScrollView.
     * @param selectedRow The row for the current value, or null (nothing to do).
     * @returns void — scrolls to reveal {@code selectedRow} once laid out.
     */
    private void _optScrollToRow(android.widget.ScrollView scroll, View selectedRow) { // scrolls popup to centre the selected row
        if (selectedRow == null) return;                                     // nothing to scroll to
        scroll.post(() -> {                                                   // defer until layout has actually happened
            int target = selectedRow.getTop() - (scroll.getHeight() - selectedRow.getHeight()) / 2; // compute a centering scroll offset
            scroll.scrollTo(0, Math.max(0, target));                          // scroll there, never past the top
        });
    }

    /**
     * Shows the card centred over a dimmed full-screen overlay; tapping
     * the dim area dismisses.
     *
     * @param card    Card content view (already backgrounded).
     * @param widthPx Card width.
     * @returns void — displays the overlay+card as a side effect.
     */
    private void _optShowOverlay(View card, int widthPx) {           // shows options card over a dimmed overlay
        // Guards against WindowManager.BadTokenException if the activity
        // finished before this ran - see ColorWheelPopup.show() for the
        // full explanation.
        if (Main.isFinishing() || Main.isDestroyed()) return;                // activity is going away, don't show

        android.widget.FrameLayout root = new android.widget.FrameLayout(Main); // full-screen overlay root
        root.setBackgroundColor(ThemeManager.getColor(Main, R.color.overlay_black_67)); // dimmed backdrop color

        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                widthPx, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER); // fixed width, centered card
        root.addView(card, lp);                                               // add the card to the overlay, centered

        card.setClickable(true);                 // swallow taps so the card never self-dismisses
        root.setOnClickListener(v -> { if (_optionsPopup != null) _optionsPopup.dismiss(); }); // tapping the dim area dismisses

        _optionsPopup = new android.widget.PopupWindow(root,
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, true); // full-screen popup window
        _optionsPopup.setOutsideTouchable(true);                              // tapping outside the popup also dismisses
        _optionsPopup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0)); // transparent popup background (root supplies the dim)
        try {
            _optionsPopup.showAtLocation(Main.getWindow().getDecorView(),
                    android.view.Gravity.NO_GRAVITY, 0, 0);                   // show full-screen over the activity's decor view
        } catch (android.view.WindowManager.BadTokenException e) {
            _optionsPopup = null;                                             // clear the reference on failure
            return; // activity finished in the gap between the check above and here
        }

        root.setAlpha(0f);                                                     // start overlay fully transparent
        root.animate().alpha(1f).setDuration(160).start();                    // fade the dim overlay in
        card.setTranslationY(_optPx(14));                                      // start card slightly offset downward
        card.animate().translationY(0f).setDuration(200)
                .setInterpolator(new DecelerateInterpolator()).start();       // slide card into place, decelerating
    }

    /**
     * Applies the tapped option and closes the popup.
     *
     * @param id          Arduino EEPROM setting id.
     * @param optionIndex Index of the tapped option.
     * @returns void — applies the option and dismisses the popup.
     */
    private void _optPick(int id, int optionIndex) {                 // applies tapped option and dismisses popup
        _selectOption(id, optionIndex);                                        // apply the tapped option
        if (_optionsPopup != null) _optionsPopup.dismiss();                   // close the popup
    }

    /**
     * Builds the popup title strip (label + underline) at the top of the
     * card.
     *
     * @param box  Card container to append the title into.
     * @param text Title text.
     * @returns void — appends the title strip to {@code box}.
     */
    private void _optAddTitle(android.widget.LinearLayout box, String text) { // adds title strip with underline to popup
        TextView title = new TextView(Main);                                   // the title text view
        title.setText(text);                                                    // set the title text
        title.setAllCaps(true);                                                 // force uppercase display
        title.setLetterSpacing(0.09f);                                         // wide letter spacing for title style
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12);       // title text size, sp
        title.setTypeface(null, Typeface.BOLD_ITALIC);                        // bold italic title
        title.setTextColor(_optTitle());                                        // theme-resolved title color
        title.setPadding(_optPx(16), _optPx(12), _optPx(16), _optPx(10));     // title padding
        box.addView(title);                                                      // add title to the card

        View line = new View(Main);                                             // underline divider below the title
        line.setBackgroundColor(_optLine());                                    // theme-resolved divider color
        box.addView(line, new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, _optPx(1)));               // full width, 1dp tall
    }

    /**
     * Applies a newly tapped option and sends the change.
     *
     * @param id          Arduino EEPROM setting id.
     * @param optionIndex Index of the newly selected option.
     * @returns void — updates state, UI, and sends the change.
     */
    private void _selectOption(int id, int optionIndex) {           // applies a newly tapped option, sends change
        SettingInfo s = _byId(id);                                              // this setting's current metadata
        s.setCurrentValue(optionIndex);                                         // commit the new option index
        _updateSelectableDisplay(id);                                           // refresh the row's display

        String opt = s.options()[optionIndex];                                  // the newly selected option's display name
        Main._Toast(s.description() + " > " + opt);                            // confirm via toast
        Main._Console(false, "►►",
                "SETTING {{#C}" + s.description() + "{##}} > {{#Y}" + opt + "{##}}"); // log to the app console

        DATAs.sendSetting(id, SET_Info, SET_TOTAL);                            // send the new value to the Arduino
    }

    /**
     * Refreshes a selectable row's header text and highlights the
     * selected option.
     *
     * @param id Arduino EEPROM setting id.
     * @returns void — updates the row's display as a side effect.
     */
    private void _updateSelectableDisplay(int id) {                 // refreshes selectable row's header/chip highlight
        SettingInfo s = _byId(id);                                              // this setting's current metadata
        RowViews rv = SET_Rows[id];                                             // this row's view bundle
        if (rv == null) return;                                                  // row not built yet

        int val = s.currentValue();                                              // currently selected option index

        // Chip rows: optionsContainer is empty (chips live in a sibling scroll view)
        boolean isChipRow = (rv.optionsContainer != null
                && rv.optionsContainer.getChildCount() == 0
                && rv.chevron != null
                && rv.chevron.getVisibility() == View.GONE);                    // detects the chip-row layout signature

        if (isChipRow) {                                                          // this row is an inline chip row
            // Highlight selected chip, dim others
            int selBg   = ThemeManager.getColor(Main, R.color.tab_active_tint); // selected chip fill color
            int selText = ThemeManager.getColor(Main, R.color.skbar_settings_title); // selected chip text color
            int defText = ThemeManager.getColor(Main, R.color.skbar_section_text_color); // unselected chip text color
            int stroke  = ThemeManager.getColor(Main, R.color.skbar_track_color); // chip border color
            float dp    = Main.getResources().getDisplayMetrics().density;      // density for dp-to-px conversions
            for (int i = 0; i < rv.optionViews.length; i++) {                    // walk every chip
                android.graphics.drawable.GradientDrawable d =
                        (android.graphics.drawable.GradientDrawable) rv.optionViews[i].getBackground(); // this chip's background
                d.setColor(i == val
                        ? selBg
                        : android.graphics.Color.TRANSPARENT);                    // filled if selected, transparent otherwise
                d.setStroke((int)(1 * dp), stroke);                               // reapply the themed border
                rv.optionViews[i].setTextColor(i == val ? selText : defText);    // apply the matching text color
            }
        } else {                                                                   // this row is a popup-driven dropdown row
            // Dropdown row: just refresh the header's value text. The popup
            // itself is rebuilt fresh (with correct highlighting) every time
            // it's opened, so there's no persistent list to re-highlight here.
            rv.value.setText(s.options()[val]);                                   // update the header's displayed option text
        }
    }

    // --------------------------------------------------------
    // Background image filmstrip
    // --------------------------------------------------------
    /**
     * Styles the footer BG button and wires it to the background
     * selector.
     *
     * Tap opens BackgroundPopup - a vertical, scrolling list where the
     * file name sits beside its thumbnail. Long-press still jumps
     * straight to the folder picker, same as the old inline label did.
     *
     * The button doubles as the status label: MainActivity writes the
     * active GIF name onto it through SET_BG_Text, which now points
     * here.
     *
     * @returns void — wires listeners as a side effect.
     */
    private void _setupBackgroundButton() {                          // wires footer BG button to BackgroundPopup
        if (SET_BG_Text == null) return;                                        // view not bound, nothing to wire

        SET_BG_Text.setTextColor(ThemeManager.getColor(Main, R.color.skbar_settings_title)); // apply theme text color

        SET_BG_Text.setOnLongClickListener(v -> {                                // long-press jumps to the folder picker
            Main._openBackgroundFolderPicker();                                  // launch the SAF folder picker
            return true;                                                          // consume the long-click
        });

        SET_BG_Text.setOnClickListener(v -> {                                    // tap opens the background selector
            Main._ShakeButton(SET_BG_Text, 300);                                 // brief shake feedback
            String current = Main.getSharedPreferences("FuZz_Background", android.content.Context.MODE_PRIVATE)
                    .getString("BG_FILE", null);                                  // currently active background file name
            new BackgroundPopup(Main).show(SET_BG_Text, current);                // show the background selector popup
        });
    }

    // --------------------------------------------------------
    // TestMode segmented chip row
    // --------------------------------------------------------
    /**
     * Styles the footer TEST button and wires it to the tabbed
     * test-mode popup.
     *
     * The old inline chip row needed two taps to reach an option - one
     * for the chip, one in the popup it opened. One tabbed surface
     * replaces both: the tab strip carries what the chips used to, and
     * switching tabs only swaps the option list.
     *
     * @returns void — wires listeners as a side effect.
     */
    private void _setupTestModeButton() {                            // wires footer TEST button to tabbed picker
        if (_testModeLabel == null) return;                                     // view not bound, nothing to wire

        _testModeLabel.setTextColor(ThemeManager.getColor(Main, R.color.skbar_settings_title)); // apply theme text color
        _testModeLabel.setOnClickListener(v -> {                                 // tap opens the tabbed test-mode picker
            Main._ShakeButton(_testModeLabel, 300);                              // brief shake feedback
            _showTestModePopup(_testModeLabel);                                  // show the tabbed picker
        });
    }

    /**
     * Opens the tabbed test-mode picker.
     *
     * Tabs mirror SET_TestMode; the option lists and their command
     * values are unchanged from the old per-chip popups (firmware
     * &#64;-protocol):
     *   TV       - ON (&#64;01) / OFF (&#64;02)
     *   MOTION   - COM (&#64;04) / BED (&#64;05)
     *   UDPRAW   - ON (&#64;03) / OFF (&#64;00, stream stops and test mode cancels)
     *   DIFFUSER - one-shot &#64;Dvv: OFF (00), modes (01-04), RANDOM COLOR (FF)
     *   LUX      - forced level &#64;Lvv (01-04), held ~120 s on the Arduino
     *
     * @param anchor View used as the popup's window token.
     * @returns void — displays the tabbed picker as a side effect.
     */
    private void _showTestModePopup(View anchor) {                  // opens the tabbed test-mode picker
        // NONE is no longer a tab - CANCEL is pinned in the popup footer, so
        // tab indices here are shifted by one against SET_TestMode, whose
        // entry 0 is still NONE. _sendTestModePick() is fed tab + 1 to keep
        // the highlight aligned with that array.
        TestModePopup.Tab[] tabs = new TestModePopup.Tab[]{               // one tab per test-mode category
                new TestModePopup.Tab("TV",     new String[]{"ON", "OFF"},   new int[]{1, 2}),
                new TestModePopup.Tab("MOTION", new String[]{"COM", "BED"},  new int[]{4, 5}),
                new TestModePopup.Tab("UDPRAW", new String[]{"ON", "OFF"},   new int[]{3, 0}),
                new TestModePopup.Tab("DIFFUSER", new String[]{"OFF", "CONTINUOUS", "10 SEC",
                        "2H AFTER SLEEP", "4H AFTER SLEEP", "RANDOM COLOR"},
                        new int[]{0, 1, 2, 3, 4, 0xFF}),
                new TestModePopup.Tab("LUX",    new String[]{"LUX 1", "LUX 2", "LUX 3", "LUX 4"},
                        new int[]{1, 2, 3, 4})
        };

        new TestModePopup(Main).showTabs(anchor, tabs, _activeTestMode - 1, (tab, value, label) -> { // show tabs, seeded from the active mode
            final int slot = tab + 1;                       // index into SET_TestMode
            switch (tab) {                                                   // dispatch by tab index
                case TestModePopup.TAB_CANCEL:
                    _sendTestModePick(0, "NONE", () -> DATAs.sendTestMode(0)); // CANCEL resets to NONE
                    break;
                case 0: _sendTestModePick(slot, "TV " + label,     () -> DATAs.sendTestMode(value)); break; // TV tab pick
                case 1: _sendTestModePick(slot, "MOTION " + label, () -> DATAs.sendTestMode(value)); break; // MOTION tab pick
                // UDPRAW OFF drops the whole test latch, so it reports as NONE
                case 2: _sendTestModePick(value == 0 ? 0 : slot, "UDPRAW " + label,
                                () -> DATAs.sendTestMode(value)); break;      // UDPRAW tab pick, OFF resets to NONE
                case 3: _sendTestModePick(slot, "DIFFUSER " + label, () -> DATAs.sendTestDiffuser(value)); break; // DIFFUSER tab pick
                case 4: _sendTestModePick(slot, label, () -> DATAs.sendTestLux(value)); break; // LUX tab pick
            }
        });
    }

        /**
     * Shared tail of every test-mode pick: highlight chip, toast, send.
     *
     * @param activeIdx Chip index to highlight (0 resets to NONE).
     * @param toast     Text shown after "TEST MODE > ".
     * @param sender    The UDP send call for this pick.
     * @returns void — updates state, notifies, and sends the pick.
     */
    private void _sendTestModePick(int activeIdx, String toast, Runnable sender) { // shared tail: highlight, toast, send test pick
        _activeTestMode = activeIdx;                                       // commit the newly active chip index
        Main._Toast("TEST MODE > " + toast);                              // confirm via toast
        sender.run();                                                       // fire the actual UDP send for this pick
        _refreshTestModeChipColors();                                       // re-highlight the TestMode chips
    }

    /**
     * Re-tints every TestMode chip to the active theme, using
     * _activeTestMode to know which is selected.
     *
     * @returns void — retints every chip as a side effect.
     */
    private void _refreshTestModeChipColors() {                    // re-tints TestMode chips to active theme
        if (SET_TESTMODE_ChipRow == null) return;                          // no chip row bound (unused legacy field)
        int selBg   = ThemeManager.getColor(Main, R.color.tab_active_tint); // selected chip fill color
        int selText = ThemeManager.getColor(Main, R.color.skbar_settings_title); // selected chip text color
        int defText = ThemeManager.getColor(Main, R.color.skbar_section_text_color); // unselected chip text color
        int defBg   = android.graphics.Color.TRANSPARENT;                  // unselected chip fill color
        int stroke  = ThemeManager.getColor(Main, R.color.skbar_track_color); // chip border color
        float dp    = Main.getResources().getDisplayMetrics().density;     // density for dp-to-px conversions

        for (int i = 0; i < SET_TESTMODE_ChipRow.getChildCount(); i++) {   // walk every chip
            View child = SET_TESTMODE_ChipRow.getChildAt(i);                // this chip view
            if (!(child instanceof TextView)) continue;                     // skip non-chip children
            boolean sel = (i == _activeTestMode);                           // whether this chip is currently active
            android.graphics.drawable.Drawable bgDraw = child.getBackground(); // this chip's background drawable
            if (bgDraw instanceof android.graphics.drawable.GradientDrawable) { // expected drawable type
                android.graphics.drawable.GradientDrawable g =
                        (android.graphics.drawable.GradientDrawable) bgDraw.mutate(); // mutate to avoid shared-state issues
                g.setColor(sel ? selBg : defBg);                             // filled if selected, transparent otherwise
                g.setStroke((int)(1 * dp), stroke);                         // reapply the themed border
            }
            ((TextView) child).setTextColor(sel ? selText : defText);       // apply the matching text color
        }
    }

    // --------------------------------------------------------
    // Settings buttons
    // --------------------------------------------------------
    /**
     * Attaches listeners to the Default and Enable/Disable buttons.
     *
     * @returns void — wires listeners as a side effect.
     */
    private void _setupButtons() {                                  // wires Info/Default/EnableDisable/Theme footer buttons

        // ── Info (button tap/hold reference) ────────────────
        SET_BTN_Info.setTextColor(ThemeManager.getColor(Main, R.color.skbar_settings_title)); // apply theme text color
        SET_BTN_Info.setOnClickListener(v -> new ButtonGuidePopup(Main).show(SET_BTN_Info)); // tap opens the button reference card

        // ── Default (reset all settings) - press & hold to confirm ──
        SET_BTN_Default.setTextColor(ThemeManager.getColor(Main, R.color.text_default)); // apply neutral text color
        SET_BTN_Default.setOnClickListener(v ->
                Main._Toast("HOLD to reset all settings to default"));    // plain tap just reminds to hold
        SET_BTN_Default.setOnLongClickListener(v -> {                      // hold actually resets everything
            Main._ShakeButton(SET_BTN_Default, 1500);                      // longer shake feedback for a destructive action
            Main._Toast("[RESET SETTINGS]");                               // confirm via toast
            Main._Console(false, "►►", "{#R}RESET SETTINGS{##}");        // log the reset to the console

            for (int i = 0; i < SET_Info.size(); i++) {                    // walk every setting
                SettingInfo si = SET_Info.get(i);                           // this setting's metadata
                Main._Console(false, "►►",
                        "set default [{#C}" + si.description()
                        + "{##}] to [{#Y}" + si.defaultValue() + "{##}]"); // log each setting's default being applied
            }

            // Send all defaults, then request fresh values from Arduino
            DATAs.sendSetting(SET_TOTAL, SET_Info, SET_TOTAL);            // send the "reset to defaults" sentinel
            for (SettingInfo si : SET_Info) applyReceivedSetting(si.id(), si.defaultValue()); // show them right away
            // The board may still be busy with the write and miss a request
            // sent right behind it, so ask for the real values a bit later.
            SET_BTN_Default.postDelayed(() -> DATAs.sendSetting(-1, SET_Info, SET_TOTAL), 1000);
            return true;                                                    // consume the long-click
        });

        // ── Enable / Disable LED strip - press & hold to confirm ──
        SET_BTN_EnableDisable.setOnClickListener(v ->
                Main._Toast("Hold for " + (STS.isEnabled() ? "Disable" : "Enable") + " System")); // plain tap just reminds to hold
        SET_BTN_EnableDisable.setOnLongClickListener(v -> {                 // hold actually toggles the strip
            Main._ShakeButton(SET_BTN_EnableDisable, 500);                 // shake feedback

            // 'X' is a toggle, so the resulting state is the opposite of the
            // current one. Go through STS.applyEnable() (the same entry point
            // the real firmware status packet uses) so currentEnableDisable and
            // the button label update together immediately, rather than only
            // touching the label here and leaving STS stale until the next
            // status round-trip - that mismatch was why every press reported
            // the same "ENABLED" toast regardless of direction.
            boolean wasEnabled = STS.isEnabled();                          // state before this toggle
            DATAs.sendEnableDisable(STS.getEnableDisable());               // send the toggle command
            STS.applyEnable(!wasEnabled);                                  // update local state immediately, mirroring firmware behavior

            Main._Toast("LED's  " + (wasEnabled ? "DISABLED" : "ENABLED")); // confirm via toast
            Main._Console(false, "►►",
                    "LED's " + (wasEnabled
                        ? "{#R}DISABLED{##}" : "{#G}ENABLED{##}"));        // log the new state to the console
            return true;                                                     // consume the long-click
        });

        // ── Theme picker ───────────────────────────────────────
        SET_BTN_Theme.setTextColor(ThemeManager.getColor(Main, R.color.skbar_settings_title)); // apply theme text color
        SET_BTN_Theme.setOnClickListener(v -> {                             // tap opens the theme picker
            Main._ShakeButton(SET_BTN_Theme, 300);                          // brief shake feedback
            new ThemePopup(Main).show(SET_BTN_Theme, this::applyTheme);    // show the theme picker, applying the pick on select
        });
    }

    // ========================================================
    //  Public API  (used by DATAr and LED)
    // ========================================================

    /**
     * Applies a setting value received from the Arduino to the UI.
     * Validates range, updates SettingInfo, and refreshes whichever
     * widget that setting's row actually has. Called by
     * DATAr._recvSettings().
     *
     * @param id    Arduino EEPROM setting id 0..SET_TOTAL-1 (NOT a list position).
     * @param value Raw value received (already hex-decoded by DATAr).
     * @returns void — updates state and the row's widget as a side effect.
     */
    public void applyReceivedSetting(int id, int value) {          // applies an Arduino-reported setting value to UI
        SettingInfo si = _byId(id);                                        // this setting's current metadata
        if (si == null) return; // unknown id - nothing registered for it

        // Clamp to valid range if numeric (not options-mode)
        if (si.maxValue() > 1) {                                            // numeric setting, not options-driven
            if (value < si.minValue()) value = si.minValue();              // clamp below minimum
            else if (value > si.maxValue()) value = si.maxValue();         // clamp above maximum
        }

        si.setCurrentValue(value);                                          // commit the received value

        RowViews rv = SET_Rows[id];                                         // this row's view bundle
        if (rv == null) return;                                             // row not built yet

        switch (si.type()) {                                                // refresh the matching widget type
            case SettingInfo.TYPE_SWITCH:
                rv.suppressSwitchEvent = true;                              // guard against re-firing the change listener
                rv.checkBox.setChecked(value == 1);                         // apply the received checked state
                rv.suppressSwitchEvent = false;                             // re-arm the change listener
                break;
            case SettingInfo.TYPE_SELECTABLE:
                _updateSelectableDisplay(id);                               // refresh the selectable row's display
                break;
            default: // TYPE_TIME, TYPE_DELAY, TYPE_INCREMENTAL, TYPE_BRIGHTNESS
                rv.seekBar.setProgress(value);                              // apply the received slider position
                _updateBarValueLabel(id, value);                            // refresh the bar row's label/steppers
                break;
        }
    }

    /**
     * Looks up a setting by its Arduino EEPROM id.
     *
     * @param id Arduino EEPROM setting id (NOT a list position).
     * @returns SettingInfo registered for that id, or null if none (read by DATAr for clamping).
     */
    public SettingInfo getSettingInfo(int id) {                    // looks up SettingInfo by Arduino id
        return _byId(id);                                                    // direct id-indexed lookup
    }

    /**
     * Checks whether a setting is registered for a given id.
     *
     * @param id Arduino EEPROM setting id to check.
     * @returns True if a setting is registered for that id. Use this (not
     *          getSettingCount()) to validate an incoming id, since
     *          SET_Info.size() no longer has any fixed relationship to id.
     */
    public boolean isValidId(int id) {                              // checks if a setting is registered for that id
        return id >= 0 && id < SET_TOTAL && SET_InfoById[id] != null;      // bounds-check then presence-check
    }

    /**
     * Returns the total number of registered settings.
     *
     * @returns Total number of settings in SET_Info.
     */
    public int getSettingCount() {                                  // returns total registered settings count
        return SET_Info.size();                                              // size of the visual-order list
    }

    /**
     * Reads the current value of the HB_Dual setting (id 31). 0 = dual
     * colour off, non-zero = on. Called by LED.updateColor() to decide
     * the HB LED split rendering.
     *
     * @returns currentValue of the setting whose id is SET_HB_Dual.
     */
    public int getHBDualValue() {                                   // returns HB dual-color setting's current value
        return _byId(SET_HB_Dual).currentValue();                            // direct lookup by the known constant id
    }

    /**
     * Reads the current value of Motion's RANDOM COLOR setting (id 10).
     * 0 = off, non-zero = on. Called by HBEffectSimulator to decide
     * whether an active motion trigger should show a locally-simulated
     * random HB pattern.
     *
     * @returns currentValue of the setting whose id is SET_MotionRandomColor.
     */
    public int getMotionRandomColorValue() {                       // returns Motion random-color setting's current value
        return _byId(SET_MotionRandomColor).currentValue();                  // direct lookup by the known constant id
    }

    /**
     * Returns the currently configured idle HB effect id.
     *
     * @returns Idle HB effect id (0=static, 1-14=animated).
     */
    public int getHBEffectValue() {                                 // returns configured idle HB effect id
        return _byId(SET_HB_Effect).currentValue();                          // direct lookup by the known constant id
    }

    /**
     * Returns the idle HB effect frame period.
     *
     * @returns Idle HB effect frame period, in ms.
     */
    public int getHBEffectSpeedValue() {                            // returns idle HB effect frame period
        return _byId(SET_HB_EffectSpeed).currentValue();                     // direct lookup by the known constant id
    }

    /**
     * Returns the HB effect id played while the TV is turning on.
     *
     * @returns HB effect id (0-3) played while the TV is turning on.
     */
    public int getTvOnHBEffectValue() {                             // returns HB effect id played on TV-on
        return _byId(SET_TvOnHBEffect).currentValue();                       // direct lookup by the known constant id
    }

    /**
     * Updates the Enable/Disable button label and colour. Called by STS
     * after a status packet changes STS_EnableDisable.
     *
     * @param enabled True = currently enabled, false = disabled.
     * @returns void — updates the button's text/color as a side effect.
     */
    public void updateEnableDisableButton(boolean enabled) {       // updates Enable/Disable button label/color
        SET_BTN_EnableDisable.setText(enabled ? "DISABLE" : "ENABLE");      // label reflects the action available, not the current state
        SET_BTN_EnableDisable.setTextColor(
                enabled ? ContextCompat.getColor(Main, R.color.action_disable_warn)
                        : ThemeManager.getColor(Main, R.color.text_default)); // warn color when enabled (disabling is the "risky" action)
    }

    // ========================================================
    //  Theming
    // ========================================================

    /**
     * Persists + activates a new accent theme. The handful of
     * accent-tinted views (theme button, category titles/stripes,
     * selected tab, selected chips, row chevrons/steppers) crossfade
     * from the old accent to the new one over ~450ms; _repaintFullTheme()
     * then does one exact final repaint of every themed view (no rebuild
     * → no risk of losing any live setting value or scroll/expand
     * state). The crossfade is purely a preview - correctness always
     * comes from the final repaint. Called from the THEME button's
     * ThemePopup callback.
     *
     * @param theme The newly-picked theme (CRIMSON ... VIOLET).
     * @returns void — persists the theme and animates the transition.
     */
    public void applyTheme(ThemeManager.Theme theme) {              // persists new theme, crossfades accent chrome
        int oldAccent   = ThemeManager.getColor(Main, R.color.skbar_settings_title); // accent color before the switch
        int oldActiveBg = ThemeManager.getColor(Main, R.color.tab_active_tint); // active-tab background before the switch

        ThemeManager.setCurrentTheme(Main, theme);                          // persist and activate the new theme

        int newAccent   = ThemeManager.getColor(Main, R.color.skbar_settings_title); // accent color after the switch
        int newActiveBg = ThemeManager.getColor(Main, R.color.tab_active_tint); // active-tab background after the switch

        if (_themeAnim != null) _themeAnim.cancel();                        // cancel any in-flight crossfade

        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);                 // drives the crossfade progress
        anim.setDuration(450);                                               // over 450ms
        anim.setInterpolator(new DecelerateInterpolator(1.2f));            // decelerating easing
        final ArgbEvaluator argb = new ArgbEvaluator();                     // color interpolator

        anim.addUpdateListener(a -> {                                        // on each animation frame
            float f = (float) a.getAnimatedValue();                          // current crossfade progress, 0-1
            int blendAccent   = (int) argb.evaluate(f, oldAccent,   newAccent); // interpolated accent color
            int blendActiveBg = (int) argb.evaluate(f, oldActiveBg, newActiveBg); // interpolated active-tab background
            _paintAccentBlend(blendAccent, blendActiveBg);                   // preview-paint the accent-tinted subset
        });

        anim.addListener(new AnimatorListenerAdapter() {                    // detects cancellation vs natural completion
            boolean cancelled = false;                                       // whether this animation was cancelled

            @Override public void onAnimationCancel(Animator animation) {   // fired if a newer theme pick supersedes this one
                cancelled = true;                                            // remember this was cancelled
            }

            @Override public void onAnimationEnd(Animator animation) {      // fired when the crossfade finishes or is cancelled
                if (cancelled) return; // a newer theme pick already took over
                _repaintFullTheme();                                         // do the exact final repaint
                Main._Toast("THEME > " + theme.label());                    // confirm via toast
            }
        });

        _themeAnim = anim;                                                   // track this animator for future cancellation
        anim.start();                                                        // begin the crossfade
    }

    /**
     * Exact, non-animated repaint of every themed view - the single
     * source of correctness.
     *
     * @returns void — retints every themed view as a side effect.
     */
    private void _repaintFullTheme() {                              // exact final repaint of every themed view
        // Buttons
        SET_BTN_Info.setTextColor(ThemeManager.getColor(Main, R.color.skbar_settings_title)); // final INFO button color
        SET_BTN_Default.setTextColor(ThemeManager.getColor(Main, R.color.text_default)); // final RESET button color
        SET_BTN_Theme.setTextColor(ThemeManager.getColor(Main, R.color.skbar_settings_title)); // final THEME button color
        updateEnableDisableButton(STS.isEnabled());                          // final ENABLE/DISABLE button label+color

        // Category headers (title text + gradient stripe)
        for (TextView t : _catTitleViews) {                                  // walk every category title
            t.setTextColor(ThemeManager.getColor(Main, R.color.skbar_settings_title)); // final title color
        }
        for (View stripe : _catStripeViews) _tintCatStripe(stripe);         // final stripe color, every category
        for (View line   : _catLineViews) _tintGlowDivider(line);           // final divider color, every category
        _tintStaticChrome();                                                  // final static chrome colors

        // Every row: chrome (label/value/steppers/switch track) + selectable highlighting
        for (int id = 0; id < SET_TOTAL; id++) {                             // walk every possible setting id
            RowViews rv = SET_Rows[id];                                      // this id's row bundle, if built
            if (rv == null) continue;                                        // no row built for this id
            _tintRowChrome(rv);                                              // final chrome colors for this row
            if (rv.optionViews != null) _updateSelectableDisplay(id);       // final selectable highlighting, if applicable
        }

        // Category tabs, TestMode chips, BG label pill
        _refreshCategoryTabColors();                                         // final tab bar colors
        _refreshTestModeChipColors();                                        // final TestMode chip colors
        _setupBackgroundButton();     // idempotent re-style + listener re-bind, no state to lose

        // Cross-module chrome that lives outside the Settings panel
        STS.applyThemeColors();                                              // retint the status row
        Main.applyThemeColors();                                             // retint Main's own chrome
    }

    /**
     * Paints only the accent-tinted subset of settings chrome with the
     * given (possibly blended) colors - the crossfade preview shown
     * while a theme switch animates. Never the source of truth for
     * correctness; see _repaintFullTheme().
     *
     * @param accent   Blended skbar_settings_title color for this frame.
     * @param activeBg Blended tab_active_tint color for this frame.
     * @returns void — paints the accent-tinted subset as a side effect.
     */
    private void _paintAccentBlend(int accent, int activeBg) {      // paints crossfade-preview accent colors mid-animation
        if (SET_BTN_Info != null) SET_BTN_Info.setTextColor(accent);        // preview-paint INFO button
        if (SET_BTN_Theme != null) SET_BTN_Theme.setTextColor(accent);      // preview-paint THEME button

        for (TextView t : _catTitleViews) t.setTextColor(accent);           // preview-paint every category title
        for (View stripe : _catStripeViews) _tintCatStripe(stripe, accent); // preview-paint every category stripe

        _blendCategoryTabAccent(accent, activeBg);                          // preview-paint the selected category tab
        _blendTestModeChipAccent(accent, activeBg);                         // preview-paint the selected TestMode chip

        for (int id = 0; id < SET_TOTAL; id++) {                             // walk every possible setting id
            RowViews rv = SET_Rows[id];                                      // this id's row bundle, if built
            if (rv == null) continue;                                        // no row built for this id
            if (rv.chevron   != null) rv.chevron.setTextColor(accent);      // preview-paint chevron
            if (rv.stepMinus instanceof TextView) ((TextView) rv.stepMinus).setTextColor(accent); // preview-paint minus stepper
            if (rv.stepPlus  instanceof TextView) ((TextView) rv.stepPlus).setTextColor(accent); // preview-paint plus stepper
            if (rv.optionViews != null) _blendSelectableAccent(id, rv, accent, activeBg); // preview-paint selected option highlight
        }
    }

    /**
     * Crossfade preview: re-tints just the selected category tab's
     * fill/border/text.
     *
     * @param accent   Blended accent color for this frame.
     * @param activeBg Blended active-tab background color for this frame.
     * @returns void — retints the selected tab as a side effect.
     */
    private void _blendCategoryTabAccent(int accent, int activeBg) { // crossfade-preview for selected category tab
        android.widget.LinearLayout tabRow = Main.findViewById(R.id.settings_tab_row); // tab bar container
        if (tabRow == null) return;                                          // no tab bar in this layout
        float dp = Main.getResources().getDisplayMetrics().density;         // density for dp-to-px conversions

        int tabIndex = 0;                                                    // running index skipping the leading spacer
        for (int i = 0; i < tabRow.getChildCount(); i++) {                   // walk every child of the tab row
            View child = tabRow.getChildAt(i);                               // this child view
            if (!(child instanceof TextView)) continue; // skip start/end Space
            if (tabIndex == _activeTab) {                                    // only repaint the currently active tab
                android.graphics.drawable.GradientDrawable bg =
                        new android.graphics.drawable.GradientDrawable();    // repainted background for the active tab
                bg.setCornerRadius(4 * dp);                                   // rounded tab corners
                bg.setColor(activeBg);                                        // blended active background
                bg.setStroke((int) (1 * dp), accent);                        // blended accent border
                child.setBackground(bg);                                      // apply the repainted background
                ((TextView) child).setTextColor(accent);                     // apply the blended text color
            }
            tabIndex++;                                                       // advance the tab-only index
        }
    }

    /**
     * Crossfade preview: re-tints just the selected TestMode chip's
     * fill/text.
     *
     * @param accent   Blended accent color for this frame.
     * @param activeBg Blended active-chip background color for this frame.
     * @returns void — retints the selected chip as a side effect.
     */
    private void _blendTestModeChipAccent(int accent, int activeBg) { // crossfade-preview for selected TestMode chip
        if (SET_TESTMODE_ChipRow == null) return;                            // no chip row bound (unused legacy field)
        for (int i = 0; i < SET_TESTMODE_ChipRow.getChildCount(); i++) {     // walk every chip
            if (i != _activeTestMode) continue;                              // only repaint the currently active chip
            View child = SET_TESTMODE_ChipRow.getChildAt(i);                 // this chip view
            if (!(child instanceof TextView)) continue;                      // skip non-chip children

            android.graphics.drawable.Drawable bgDraw = child.getBackground(); // this chip's background drawable
            if (bgDraw instanceof android.graphics.drawable.GradientDrawable) { // expected drawable type
                ((android.graphics.drawable.GradientDrawable) bgDraw.mutate()).setColor(activeBg); // apply the blended fill
            }
            ((TextView) child).setTextColor(accent);                          // apply the blended text color
        }
    }

    /**
     * Crossfade preview: re-tints just the currently-selected option's
     * accent highlight.
     *
     * @param id       Arduino EEPROM setting id.
     * @param rv       This row's view bundle.
     * @param accent   Blended accent color for this frame.
     * @param activeBg Blended active-chip background color for this frame.
     * @returns void — retints the selected option as a side effect.
     */
    private void _blendSelectableAccent(int id, RowViews rv, int accent, int activeBg) { // crossfade-preview for selected option highlight
        SettingInfo s = _byId(id);                                             // this setting's current metadata
        int val = s.currentValue();                                            // currently selected option index
        if (val < 0 || val >= rv.optionViews.length) return;                   // out of range, nothing to repaint

        boolean isChipRow = (rv.optionsContainer != null
                && rv.optionsContainer.getChildCount() == 0
                && rv.chevron != null
                && rv.chevron.getVisibility() == View.GONE);                    // detects the chip-row layout signature

        if (isChipRow) {                                                         // inline chip row: repaint fill + text
            android.graphics.drawable.Drawable bgDraw = rv.optionViews[val].getBackground(); // selected chip's background drawable
            if (bgDraw instanceof android.graphics.drawable.GradientDrawable) { // expected drawable type
                ((android.graphics.drawable.GradientDrawable) bgDraw.mutate()).setColor(activeBg); // apply the blended fill
            }
            rv.optionViews[val].setTextColor(accent);                          // apply the blended text color
        } else {                                                                  // dropdown row: text-only highlight
            rv.optionViews[val].setTextColor(accent);                          // apply the blended text color
        }
    }
}

package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        SettingInfo.java
 * Description: Metadata + live value for a single Arduino setting.
 *
 *              id - the Arduino/EEPROM identity of this setting
 *              (0..SET_TOTAL-1). THIS is what gets sent over UDP and what
 *              incoming 'SiiVV' packets are keyed by - never the position
 *              of this object inside SET_Info. Set once, explicitly, at
 *              construction, and never changes. Reordering the .add()
 *              calls in SettingsManager._populateSettings() only changes
 *              where a row is drawn on screen (top-to-bottom inside its
 *              category) - it can NEVER change which id is wired to which
 *              Arduino EEPROM slot, because that id is carried right here
 *              on the object, not inferred from list position.
 *
 *              Every setting also carries two extra pieces of information,
 *              used purely by the Android UI layer (never sent to the
 *              Arduino - only id + currentValue ever go over UDP):
 *                category - which settings section (LinearLayout) it
 *                           belongs to. One of the CAT_* constants.
 *                type     - which widget should render it. One of the
 *                           TYPE_* constants.
 *
 *              Usage (see SettingsManager._populateSettings()):
 *                SET_Info.add(new SettingInfo(31, CAT_HB, TYPE_SWITCH, 0,
 *                    0, 1, "DUAL COLOR", "off", "on"));
 *                    // ^^ id=31 - stays 31 no matter where this .add()
 *                    // line moves to.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class SettingInfo {                                            // metadata + live value for one Arduino setting

    // --------------------------------------------------------
    // Categories - one per settings section (LinearLayout)
    // --------------------------------------------------------
    public static final int CAT_TV        = 0;                       // TV settings section
    public static final int CAT_MOTION    = 1;                       // Motion settings section
    public static final int CAT_HB        = 2;                       // Heartbeat settings section
    public static final int CAT_DIFFUSER  = 3;                       // Diffuser settings section
    public static final int CAT_OTHER     = 4;                       // miscellaneous settings section
    public static final int CAT_DUALCOLOR = 5;                       // dual-color settings section
    /** Number of CAT_* constants above - sizes SettingsManager's CAT_ContainerById[]. */
    public static final int CAT_TOTAL     = 6;                       // count of defined categories

    // --------------------------------------------------------
    // Types - one per UI widget style
    // --------------------------------------------------------
    /** Named options, shown as an inline accordion - tap to expand/collapse the option list. */
    public static final int TYPE_SELECTABLE  = 1;                    // named-options accordion widget
    /** Numeric bar, value labeled in seconds. */
    public static final int TYPE_TIME_S = 2;                          // numeric bar, seconds unit
    /** Numeric bar, plain unitless step count. */
    public static final int TYPE_INCREMENTAL = 3;                     // numeric bar, unitless step count
    /** Numeric bar, value labeled in milliseconds. */
    public static final int TYPE_TIME_MS = 4;                         // numeric bar, milliseconds unit
    /** Numeric bar, plain brightness value. */
    public static final int TYPE_BRIGHTNESS  = 5;                     // numeric bar, brightness value
    /** Boolean, shown as an ON/OFF switch. */
    public static final int TYPE_SWITCH      = 6;                     // boolean ON/OFF switch widget
    /** Numeric bar, value labeled in minutes. */
    public static final int TYPE_TIME_M       = 7;                    // numeric bar, minutes unit

    int id;                                                            // Arduino/EEPROM setting id, the wire identity
    int category;                                                      // which UI section this setting belongs to
    int type;                                                          // which widget style renders this setting
    int defValue;                                                      // default/EEPROM-reset value
    int minValue;                                                      // minimum allowed value
    int maxValue;                                                      // maximum allowed value (0 = options-driven)
    int currentValue;                                                  // live current value
    String description;                                                // UI label text
    String[] options;                                                  // named options (or "off"/"on" for switches), empty for plain numerics

    /**
     * Creates one setting's metadata and seeds its current value to the
     * default.
     *
     * @param id           Arduino/EEPROM setting id (0..SET_TOTAL-1). This is
     *                     the value sent in 'SiiVV' UDP packets and the value
     *                     incoming packets are matched against - it has
     *                     nothing to do with where this SettingInfo sits in
     *                     SettingsManager's SET_Info list. Two settings must
     *                     never share an id.
     * @param category     One of the CAT_* constants.
     * @param type         One of the TYPE_* constants.
     * @param defaultValue Default value (also the EEPROM-reset value).
     * @param minValue     Minimum allowed value.
     * @param maxValue     Maximum allowed value. 0 means "options-driven":
     *                     the real max is options.length-1.
     * @param description  Label shown in the UI.
     * @param options      Named options (TYPE_SELECTABLE) or "off"/"on"
     *                     (TYPE_SWITCH). Empty for plain numeric settings.
     */
    public SettingInfo(int id, int category, int type, int defaultValue, int minValue, int maxValue,
                        String description, String... options) {     // stores all metadata, seeds current value to default
        this.id = id;                                                  // store the wire identity
        this.category = category;                                     // store the UI section
        this.type = type;                                              // store the widget style
        this.defValue = defaultValue;                                  // store the default/reset value
        this.minValue = minValue;                                      // store the minimum
        this.maxValue = maxValue;                                      // store the maximum (or 0 for options-driven)
        this.currentValue = defaultValue;                              // seed the live value to the default
        this.description = description;                                // store the UI label
        this.options = options;                                        // store the named options array
    }

    /**
     * Returns this setting's Arduino/EEPROM id.
     *
     * @returns The wire identity used in 'SiiVV' packets.
     */
    public int id() { return id; }                                  // expose id field read-only

    /**
     * Returns this setting's UI category.
     *
     * @returns One of the CAT_* constants.
     */
    public int category() { return category; }                     // expose category field read-only

    /**
     * Returns this setting's UI widget type.
     *
     * @returns One of the TYPE_* constants.
     */
    public int type() { return type; }                              // expose type field read-only

    /**
     * Returns this setting's default value.
     *
     * @returns The default/EEPROM-reset value.
     */
    public int defaultValue() { return defValue; }                 // expose defValue field read-only

    /**
     * Returns this setting's minimum allowed value.
     *
     * @returns The minimum value.
     */
    public int minValue() { return minValue; }                     // expose minValue field read-only

    /**
     * Returns this setting's maximum allowed value.
     *
     * @returns The maximum value, or 0 if options-driven.
     */
    public int maxValue() { return maxValue; }                     // expose maxValue field read-only

    /**
     * Returns this setting's UI label text.
     *
     * @returns The description string.
     */
    public String description() { return description; }            // expose description field read-only

    /**
     * Returns this setting's named options.
     *
     * @returns The options array, empty for plain numeric settings.
     */
    public String[] options() { return options; }                  // expose options field read-only

    /**
     * Returns this setting's current value.
     *
     * @returns The live current value.
     */
    public int currentValue() { return currentValue; }             // expose currentValue field read-only

    /**
     * Updates the live value, clamped to the setting's valid range.
     *
     * Note: when maxValue == 0 (options-driven settings), the real upper
     * bound is options.length-1, not maxValue itself - otherwise every
     * option past index 0 would be silently rejected.
     *
     * @param value Requested new value.
     * @returns void — updates {@code currentValue} only if within range.
     */
    public void setCurrentValue(int value) {                       // updates live value, clamped to valid range
        int effectiveMax = (maxValue == 0 && options != null && options.length > 0)
                ? options.length - 1                                    // options-driven: real max is the last option index
                : maxValue;                                             // otherwise use the declared maximum
        if (value >= minValue && value <= effectiveMax) {              // only accept values within the valid range
            this.currentValue = value;                                  // commit the new value
        }
    }
}

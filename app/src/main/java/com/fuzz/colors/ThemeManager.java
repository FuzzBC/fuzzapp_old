package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.content.Context;                                       // Android context, needed for resources/prefs access
import android.graphics.Color;                                        // HSV<->RGB color conversion helpers
import android.view.View;                                             // view type passed to tintFrameStroke

import androidx.core.content.ContextCompat;                           // resolves color resources honoring app theme overlays

import java.util.Arrays;                                              // builds the SECONDARY_ROLES set from a literal array
import java.util.HashSet;                                             // backing set implementation for SECONDARY_ROLES
import java.util.Set;                                                 // set type for SECONDARY_ROLES

/**
 * File:        ThemeManager.java
 * Description: Defines every selectable accent THEME as either a single hue
 *              rotation (CRIMSON...VIOLET) applied everywhere, or a two-hue
 *              PALETTE (BLAZE, BUBBLEGUM, ...) - a fixed colour combination:
 *              one hue ("primary") for the bright/active accents, a
 *              different hue ("secondary") for the muted/structural chrome.
 *              Either way, every role's existing saturation/value/alpha
 *              comes straight from colors.xml - only the hue(s) change, so
 *              nothing needs a hand-authored second palette. Persists the
 *              chosen theme to SharedPreferences ("FuZz_Theme"), same
 *              pattern MainActivity already uses for "FuZz_Background".
 *              Exposes getColor(ctx, colorResId) as a drop-in replacement
 *              for ContextCompat.getColor() at any accent-bearing call site
 *              - the AMBER theme (the app's original look) always returns
 *              the exact original resource value untouched.
 *
 *              How to use: swap any call site that should follow the active
 *              theme from ContextCompat.getColor(Main, R.color.X) to
 *              ThemeManager.getColor(Main, R.color.X). To change theme (and
 *              re-paint already-built views), see SettingsManager.applyTheme()
 *              - that's the single place that walks every live view and
 *              re-applies whatever ThemeManager now resolves.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class ThemeManager {                                           // static-only theme registry, resolver, and persistence

    private static final String PREFS_NAME = "FuZz_Theme";            // SharedPreferences file name for the saved theme
    private static final String PREF_KEY   = "theme_name";            // key the active theme's enum name is stored under

    /**
     * Color-resource roles considered "secondary / structural" chrome:
     * dividers, panel backgrounds, muted labels, tracks. Everything NOT
     * in this set is treated as "primary" (the bright/active accent).
     * For single-hue themes hueA == hueB, so this split has no visible
     * effect on them - it only matters for two-hue PALETTE themes.
     */
    private static final Set<Integer> SECONDARY_ROLES = new HashSet<>(Arrays.asList( // color resource ids treated as "secondary" chrome
            R.color.skbar_upper_text,                                  // secondary: settings upper label text
            R.color.skbar_track_color,                                 // secondary: seekbar track
            R.color.skbar_second_track_color,                          // secondary: seekbar secondary track
            R.color.skbar_section_text_color,                          // secondary: settings section text
            R.color.text_setting_label,                                // secondary: setting row label text
            R.color.text_secondary,                                    // secondary: general secondary text
            R.color.text_muted_grey,                                   // secondary: muted grey text
            R.color.stroke_line_color,                                 // secondary: default stroke/border color
            R.color.skbar_whole_settings,                              // secondary: settings panel background
            R.color.skbar_line_between,                                // secondary: divider line between rows
            R.color.debug_cell_bg,                                     // secondary: debug grid cell background
            R.color.toast_shadow_color,                                // secondary: toast drop shadow
            R.color.loading_idle,                                      // secondary: idle loading indicator color
            R.color.colorPrimary,                                      // secondary: app primary color (structural, not accent)
            R.color.colorPrimaryDark,                                  // secondary: app primary dark color
            R.color.btn_led_color,                                     // secondary: LED button base color
            R.color.btn_menu_leds_color,                               // secondary: LED menu button color
            R.color.panel_gradient_start,                              // secondary: panel gradient start stop
            R.color.panel_gradient_end                                 // secondary: panel gradient end stop
    ));

    /**
     * Every selectable theme. Single-hue entries come first (on-screen popup
     * order, >=15 degrees apart - near-duplicates removed); two-hue PALETTE
     * entries follow - ThemePopup inserts a divider between the groups.
     *
     * Removed hues (too close): BLOOD, VERMILION, TANGERINE, HONEY, GOLD,
     *   CHARTREUSE, FERN, MOSS, SAGE, AQUA, AZURE, COBALT.
     * Removed palettes (near-duplicate pairs): CITRUS=FOREST, COSMOS=ARCTIC,
     *   PEACOCK, EMBER=WILDFIRE, DUSK=DESERT, GALAXY=BERRY,
     *   MONSOON=LAGOON, JADE_FIRE=ORCHARD, INFERNO=SUNSET.
     */
    public enum Theme {
        // Single-hue rotations (>=11 degrees apart) - each constant's trailing comment names its hue family and gap to its neighbor
        CRIMSON  (350f, "CRIMSON"),   // deep red
        ROSE     ( 10f, "ROSE"),      // warm pink-red      gap: CRIMSON->ROSE 20 deg
        AMBER    ( 29f, "AMBER"),     // original app look — unchanged  gap 19 deg
        MARIGOLD ( 40f, "MARIGOLD"),  // warm orange        gap 11 deg
        CITRINE  ( 70f, "CITRINE"),   // yellow-green       gap 30 deg
        LIME     ( 90f, "LIME"),      // bright green       gap 20 deg
        JADE     (115f, "JADE"),      // mid-green          gap 25 deg
        MINT     (130f, "MINT"),      // cool green         gap 15 deg
        EMERALD  (145f, "EMERALD"),   // rich green         gap 15 deg
        SEAFOAM  (160f, "SEAFOAM"),   // blue-green         gap 15 deg
        TEAL     (175f, "TEAL"),      // distinct teal      gap 15 deg
        CYAN     (195f, "CYAN"),      // pure cyan          gap 20 deg
        SKY      (210f, "SKY"),       // light blue         gap 15 deg
        SAPPHIRE (235f, "SAPPHIRE"),  // deep blue          gap 25 deg
        INDIGO   (255f, "INDIGO"),    // blue-indigo        gap 20 deg
        AMETHYST (270f, "AMETHYST"),  // purple             gap 15 deg
        VIOLET   (285f, "VIOLET"),    // violet             gap 15 deg
        ORCHID   (302f, "ORCHID"),    // red-violet         gap 17 deg
        MAGENTA  (317f, "MAGENTA"),   // magenta            gap 15 deg -> wrap to CRIMSON 33 deg

        // Two-hue palettes - constructor takes (hueA primary, hueB secondary, label)
        BLAZE     (355f, 215f, "BLAZE"),     // red + azure
        BUBBLEGUM (340f, 300f, "BUBBLEGUM"), // pink + fuchsia
        TROPIC    (190f,  20f, "TROPIC"),    // cyan + coral
        FOREST    (130f,  50f, "FOREST"),    // green + gold
        ROYAL     (255f,  50f, "ROYAL"),     // indigo + gold
        NEON      (310f, 190f, "NEON"),      // magenta + cyan
        SUNSET    ( 25f, 275f, "SUNSET"),    // orange + purple
        ARCTIC    (200f, 260f, "ARCTIC"),    // ice blue + violet
        MIDNIGHT  (240f, 285f, "MIDNIGHT"),  // deep blue + violet
        BERRY     (330f, 255f, "BERRY"),     // pink + indigo
        LAGOON    (185f, 150f, "LAGOON"),    // teal + jade
        SAKURA    (335f, 130f, "SAKURA"),    // cherry pink + green
        WILDFIRE  (  5f,  50f, "WILDFIRE"),  // hot red + amber
        AURORA    (150f, 270f, "AURORA"),    // green + violet
        PRISM     (  0f, 120f, "PRISM"),     // red + green complement
        POISON    (120f, 310f, "POISON"),    // toxic green + orchid
        CARNIVAL  (345f,  55f, "CARNIVAL"),  // hot pink + gold
        ABYSS     (240f, 175f, "ABYSS"),     // deep blue + teal
        ORCHARD   ( 95f,  25f, "ORCHARD"),   // leaf green + orange
        // New palette entries
        COPPER    ( 30f, 180f, "COPPER"),    // warm copper + teal
        VENOM     ( 90f, 310f, "VENOM"),     // acid green + orchid
        BONFIRE   ( 15f, 100f, "BONFIRE"),   // fire red + forest green
        GLACIAL   (220f, 350f, "GLACIAL"),   // icy blue + crimson
        NOCTURN   (260f, 170f, "NOCTURN"),   // deep indigo + teal
        PAPAYA    ( 35f, 280f, "PAPAYA"),    // orange + violet
        HAZE      (295f, 145f, "HAZE"),      // violet + emerald
        FLARE     (  5f, 220f, "FLARE"),     // red + azure alarm contrast
        POLLEN    ( 55f, 200f, "POLLEN"),    // gold + cyan
        OXIDE     ( 20f, 150f, "OXIDE"),     // rust + seafoam
        RIPTIDE   (175f, 330f, "RIPTIDE"),   // teal + berry
        ECLIPSE   (250f,  30f, "ECLIPSE");   // deep blue + amber

        public final float hueA;                                       // hue for "primary" roles (the bright/active accent)
        public final float hueB;                                       // hue for "secondary" roles (muted/structural chrome); equals hueA for single-hue themes
        private final String label;                                    // display label shown in ThemePopup

        /**
         * Creates a single-hue theme (hueA and hueB are the same value).
         *
         * @param hue   The one hue applied to every role.
         * @param label Display label shown in ThemePopup.
         */
        Theme(float hue, String label) {                               // single-hue enum constructor
            this(hue, hue, label);                                      // delegate to two-hue constructor with equal hues
        }

        /**
         * Creates a two-hue palette theme.
         *
         * @param hueA  Hue for "primary" (bright/active accent) roles.
         * @param hueB  Hue for "secondary" (muted/structural) roles.
         * @param label Display label shown in ThemePopup.
         */
        Theme(float hueA, float hueB, String label) {                  // two-hue enum constructor
            this.hueA = hueA;                                           // store primary hue
            this.hueB = hueB;                                           // store secondary hue
            this.label = label;                                        // store display label
        }

        /**
         * Returns this theme's display label.
         *
         * @returns The label string shown in ThemePopup.
         */
        public String label() { return label; }                        // expose label field read-only

        /**
         * Reports whether this theme is a two-hue palette rather than a
         * single-hue rotation.
         *
         * @returns True for two-hue combinations (Blaze...Arctic); false for
         *          single-hue rotations (Crimson...Violet).
         */
        public boolean isPalette() { return hueA != hueB; }             // hueA differs from hueB only for palette themes

        /**
         * Resolves this theme's principal accent color.
         *
         * @param ctx Android context, needed to resolve the base resource color.
         * @returns The accent color (matches skbar_settings_title, hueA).
         */
        public int accent(Context ctx) {                                // computes the theme's headline accent color
            return ThemeManager.rotate(ctx, R.color.skbar_settings_title, hueA); // rotate the settings-title base color to hueA
        }

    }

    private static Theme current;                                      // in-memory cache of the active theme, lazily loaded from prefs once per process

    private ThemeManager() {}                                          // static-only class, never instantiated

    /**
     * Returns the currently active theme, loading and caching it from
     * SharedPreferences on first call.
     *
     * @param ctx Android context, needed to read SharedPreferences.
     * @returns The active {@link Theme}.
     */
    public static Theme getCurrentTheme(Context ctx) {                 // resolves (and caches) the active theme
        if (current == null) {                                          // not yet loaded this process
            String saved = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) // open the theme prefs file
                    .getString(PREF_KEY, Theme.AMBER.name());            // read saved theme name, default to AMBER
            Theme loaded = Theme.AMBER;                                  // fallback value if parsing fails
            try {
                loaded = Theme.valueOf(saved);                           // parse saved name back into an enum constant
            } catch (IllegalArgumentException ignored) {                 // saved value doesn't match any current enum constant
                // Unknown/old saved value - fall back to AMBER
            }
            current = loaded;                                           // cache resolved theme for the rest of this process
        }
        return current;                                                 // return cached/just-loaded theme
    }

    /**
     * Persists and activates a new theme. Does NOT touch any already-built
     * view - call SettingsManager.applyTheme() right after this to
     * re-paint the live UI.
     *
     * @param ctx   Android context, needed to write SharedPreferences.
     * @param theme The theme to make active.
     * @returns void — updates the in-memory cache and persists to prefs.
     */
    public static void setCurrentTheme(Context ctx, Theme theme) {     // persists + activates a new theme
        current = theme;                                                // update in-memory cache immediately
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)      // open the theme prefs file
                .edit().putString(PREF_KEY, theme.name()).apply();      // persist the new theme's enum name asynchronously
    }

    /**
     * Drop-in replacement for ContextCompat.getColor() at any
     * accent-bearing call site. Under the AMBER theme this returns the
     * exact original resource value (no rotation at all), so the
     * default look is pixel-identical to never having touched theming.
     * For two-hue PALETTE themes, "secondary" roles (see SECONDARY_ROLES)
     * resolve to hueB, everything else to hueA.
     *
     * @param ctx        Android context, needed to resolve resources.
     * @param colorResId Color resource id to resolve under the active theme.
     * @returns The theme-adjusted color value.
     */
    public static int getColor(Context ctx, int colorResId) {          // theme-aware getColor() replacement
        Theme t = getCurrentTheme(ctx);                                 // resolve active theme
        if (t == Theme.AMBER) return ContextCompat.getColor(ctx, colorResId); // AMBER is untouched original look, skip rotation
        float hue = SECONDARY_ROLES.contains(colorResId) ? t.hueB : t.hueA; // pick secondary or primary hue for this role
        return rotate(ctx, colorResId, hue);                            // resolve base color, then replace its hue
    }

    /**
     * Resolves a color resource, then replaces its hue only, keeping
     * saturation, value, and alpha untouched.
     *
     * @param ctx        Android context, needed to resolve the base resource color.
     * @param colorResId Color resource id to resolve.
     * @param hue        Hue to apply, in degrees [0, 360).
     * @returns The base color with its hue replaced.
     */
    static int rotate(Context ctx, int colorResId, float hue) {        // replaces a resolved color's hue only
        int base = ContextCompat.getColor(ctx, colorResId);             // resolve the original resource color
        float[] hsv = new float[3];                                     // scratch HSV triplet
        Color.colorToHSV(base, hsv);                                    // decompose base color into HSV
        hsv[0] = hue;                                                   // overwrite hue, keep saturation/value
        return Color.HSVToColor(Color.alpha(base), hsv);                // recompose color, preserving original alpha
    }

    /**
     * Re-tints a View's GradientDrawable background STROKE (border) only,
     * leaving its fill/shape/corners untouched. Used for every container
     * whose XML background is _stroke_line / _stroke_line_settings (their
     * stroke is always 2dp in this app) - effInfo, the Settings panel
     * frame, the LED action-button containers, the debug DBG/CLR/RAM
     * chips, etc. Now handles InsetDrawable wrappers safely. Safe no-op if
     * the background isn't a GradientDrawable or the view doesn't exist.
     *
     * @param ctx        Android context, needed to resolve the stroke color and density.
     * @param view       View whose background stroke should be retinted; no-op if null.
     * @param colorResId Color resource id to resolve for the new stroke color.
     * @returns void — mutates the view's background drawable in place.
     */
    public static void tintFrameStroke(Context ctx, View view, int colorResId) { // retints a view's border stroke to the active theme
        if (view == null) return;                                       // nothing to tint
        android.graphics.drawable.Drawable d = view.getBackground();    // read the view's current background drawable
        if (d == null) return;                                          // no background to tint

        // Mutate the top-level drawable (InsetDrawable or GradientDrawable)
        d = d.mutate();                                                 // ensure we're not mutating a shared drawable constant state

        // Recursively find the GradientDrawable inside (if wrapped in InsetDrawable)
        android.graphics.drawable.GradientDrawable g = _findGradient(d); // unwrap to the underlying GradientDrawable, if any
        if (g == null) return;                                          // background isn't (or doesn't wrap) a GradientDrawable

        float dp = ctx.getResources().getDisplayMetrics().density;      // read display density for dp-to-px conversion
        g.setStroke(Math.round(2 * dp), getColor(ctx, colorResId));     // apply fixed 2dp stroke width with the theme-resolved color
        // No need to setBackground() again; mutating and updating the drawable
        // already attached to the view is sufficient.
    }

    /**
     * Repaints a view's panel background to a plain, single solid color at
     * a given opacity, replacing whatever gradient fill the underlying
     * drawable (e.g. @drawable/_stroke_line) originally drew. That shared
     * drawable's own gradient starts around 29% opacity in one corner
     * (panel_gradient_start) - fine for most dialogs, but some want far
     * less see-through than that. GradientDrawable.setColor() disables
     * the gradient and switches it to a flat fill, which is exactly what
     * this needs - it does NOT touch the shared drawable's XML (only this
     * one already-mutated instance), so every other dialog reusing the
     * same drawable resource keeps its original gradient look untouched.
     *
     * @param ctx            Android context, needed to resolve the base color.
     * @param view           View whose background fill should be repainted; no-op if null or not backed by a GradientDrawable. Call AFTER tintFrameStroke() if using both - order doesn't matter functionally, but that's the existing call-site convention.
     * @param baseColorResId Color resource whose RGB is kept; its own alpha is discarded in favor of alphaPercent.
     * @param alphaPercent   0 (fully transparent) - 100 (fully opaque).
     * @returns void — mutates the view's background drawable in place.
     */
    public static void paintPanelFill(Context ctx, View view, int baseColorResId, int alphaPercent) { // repaints a dialog panel's fill to a flat solid color/opacity
        if (view == null) return;                                       // nothing to paint
        android.graphics.drawable.Drawable d = view.getBackground();    // read the view's current background drawable
        if (d == null) return;                                          // no background to paint

        d = d.mutate();                                                 // ensure we're not mutating a shared drawable constant state
        android.graphics.drawable.GradientDrawable g = _findGradient(d); // unwrap to the underlying GradientDrawable, if any
        if (g == null) return;                                          // background isn't (or doesn't wrap) a GradientDrawable

        int base = getColor(ctx, baseColorResId);                       // theme-resolved base color (its RGB is what's kept)
        int alpha = Math.round(255 * (Math.max(0, Math.min(100, alphaPercent)) / 100f)); // clamp 0-100, convert to a 0-255 alpha byte
        g.setColor(android.graphics.Color.argb(alpha,
                android.graphics.Color.red(base), android.graphics.Color.green(base), android.graphics.Color.blue(base))); // flat fill at the requested opacity, disables the gradient
    }

    /**
     * Recursively unwraps an InsetDrawable to find the GradientDrawable it
     * wraps, if any.
     *
     * @param d Drawable to search, possibly an InsetDrawable wrapping another drawable.
     * @returns The inner {@link android.graphics.drawable.GradientDrawable}, or null if none is found.
     */
    private static android.graphics.drawable.GradientDrawable _findGradient(android.graphics.drawable.Drawable d) { // recursive InsetDrawable unwrapper
        if (d instanceof android.graphics.drawable.GradientDrawable) {  // already a GradientDrawable
            return (android.graphics.drawable.GradientDrawable) d;      // return it directly
        } else if (d instanceof android.graphics.drawable.InsetDrawable) { // wrapped one more layer deep
            return _findGradient(((android.graphics.drawable.InsetDrawable) d).getDrawable()); // recurse into the wrapped drawable
        }
        return null;                                                    // neither type: no GradientDrawable found
    }
}

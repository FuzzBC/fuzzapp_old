package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.app.Activity;                                          // used to check finishing/destroyed state before showing
import android.content.Context;                                       // Android context for resources/services
import android.graphics.Typeface;                                     // bold typeface for headers/labels
import android.graphics.drawable.ColorDrawable;                       // transparent PopupWindow background
import android.graphics.drawable.GradientDrawable;                    // rounded card/row/tab backgrounds
import android.util.TypedValue;                                       // sp-unit text size helper
import android.view.Gravity;                                          // text alignment and popup placement
import android.view.View;                                             // generic view type (dividers, anchor)
import android.view.WindowManager;                                    // BadTokenException handling and dim-behind flag
import android.view.animation.DecelerateInterpolator;                 // entrance animation easing
import android.widget.LinearLayout;                                   // vertical/horizontal layout containers
import android.widget.PopupWindow;                                    // the popup window itself
import android.widget.TextView;                                       // header/option/tab text views

/**
 * File:        TestModePopup.java
 * Description: Modern option dialog for the TestMode chip row - "accent
 *              header bar" style: solid accent title strip on top of a
 *              rounded card, filled option rows below, and any "OFF" option
 *              separated at the bottom as an outlined destructive action.
 *              Dimmed backdrop, screen-centered in a FIXED position and
 *              FIXED width for every chip, scale/fade entrance. Theme-aware
 *              via ThemeManager.
 *
 *              Usage (see SettingsManager._showTestModePopup()):
 *                new TestModePopup(Main).show(chip, "TV",
 *                    new String[]{"ON", "OFF"}, new int[]{1, 2},
 *                    (value, label) -> DATAs.sendTestMode(value));
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class TestModePopup {                                          // accent-header option dialog for TestMode chips

    private static final int CARD_WIDTH_DP = 250;                     // fixed card width, dp - identical for every chip
    private static final int TABS_WIDTH_DP = 320;                     // wider card for the tabbed variant
    private static final float DIM_AMOUNT = 0.45f;                    // backdrop dim amount behind the card
    private static final int COLOR_DANGER = 0xFFF0918B;               // soft destructive tint for "OFF" actions (theme-independent by design)

    public interface OnOptionPicked {                                 // callback fired when a single-list option is tapped
        void onPicked(int value, String label);
    }

    private final Context ctx;                                        // owning context, used for resources/theming/services
    private PopupWindow popup;                                        // the currently shown popup instance, if any

    /**
     * Creates the popup helper bound to a context.
     *
     * @param ctx Android context used for resources, theming, and services.
     */
    public TestModePopup(Context ctx) {                               // stores the owning context
        this.ctx = ctx;                                                // save context for later use in show()/showTabs()
    }

    /**
     * Builds and shows a single-list option popup.
     *
     * @param anchor        Any attached view - used only as the window
     *                      token; the card always opens dead-center on screen.
     * @param title         Header text (e.g. "DIFFUSER") - shown on the accent bar.
     * @param labels        Option labels, parallel to values. "OFF" entries
     *                      are split into the outlined destructive section at the bottom.
     * @param values        Command value per option, handed to the callback.
     * @param selectedValue Value of the currently active option - that row
     *                      renders filled/highlighted so the picker shows
     *                      the current setting, not just a blank list. Pass
     *                      -1 (or any value absent from values[]) for no highlight.
     * @param callback      Fired with the tapped option; popup closes after.
     * @returns void — displays the popup as a side effect.
     */
    public void show(View anchor, String title, String[] labels, int[] values, int selectedValue, OnOptionPicked callback) { // shows single-list option popup
        // Guards against WindowManager.BadTokenException if the anchor's
        // activity finished (or the view detached) before this ran - see
        // ColorWheelPopup.show() for the full explanation.
        if (anchor.getWindowToken() == null) return;                   // anchor is detached, can't show safely
        if (ctx instanceof Activity) {                                  // context is an Activity, can check lifecycle state
            Activity act = (Activity) ctx;                              // cast for lifecycle checks
            if (act.isFinishing() || act.isDestroyed()) return;         // activity is going away, don't show
        }

        float dp = ctx.getResources().getDisplayMetrics().density;      // density for dp-to-px conversions
        int accent   = ThemeManager.getColor(ctx, R.color.tab_active_tint);       // Raw 10% tint - by design - Setup
        int titleCol = ThemeManager.getColor(ctx, R.color.skbar_settings_title);   // App-wide text/title color - Setup
        int cardBgCol = ThemeManager.getColor(ctx, R.color.skbar_whole_settings);  // theme-resolved card background color

        LinearLayout card = new LinearLayout(ctx);                     // root vertical card container
        card.setOrientation(LinearLayout.VERTICAL);                    // stack header/bar/body vertically

        // Accent header bar (top corners rounded to match the card)
        TextView header = new TextView(ctx);                           // header text view showing the title
        header.setText(title);                                          // set the passed-in header text
        header.setAllCaps(true);                                        // force uppercase display
        header.setLetterSpacing(0.14f);                                 // wide letter spacing for header style
        header.setTypeface(null, Typeface.BOLD);                        // bold header text
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);             // header text size, sp
        header.setTextColor(titleCol);                                  // theme-resolved header text color
        header.setGravity(Gravity.CENTER);                              // center header text
        header.setPadding(0, (int) (12 * dp), 0, (int) (12 * dp));      // vertical padding around header text
        GradientDrawable headerBg = new GradientDrawable();             // rounded-top header background
        headerBg.setColor(accent);                                       // 10% tint over the card - chip-selected look
        float r = 16 * dp;                                              // corner radius in px
        headerBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});    // Top corners only
        header.setBackground(headerBg);                                 // apply header background
        card.addView(header);                                           // add header to card

        // Accent underline strip below the header - the variant-8 bar, in the
        // title color itself so it follows every theme with full visibility
        View bar = new View(ctx);                                      // thin divider bar under the header
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (2 * dp)); // full width, 2dp tall
        bar.setLayoutParams(barLp);                                     // apply layout params
        bar.setBackgroundColor(titleCol);                                // divider color matches title color
        card.addView(bar);                                              // add divider to card

        // Body: normal rows, then a divided outlined "OFF" section
        LinearLayout body = new LinearLayout(ctx);                     // vertical container for option rows
        body.setOrientation(LinearLayout.VERTICAL);                    // stack rows vertically
        body.setPadding((int) (12 * dp), (int) (10 * dp), (int) (12 * dp), (int) (12 * dp)); // body inner padding

        int rowFill = _blend(cardBgCol, 0xFFFFFFFF, 0.07f);              // Slightly lifted row surface

        // Two passes: normal rows first, "OFF" entries always rendered last
        // in the divided destructive section - regardless of input order.
        for (int pass = 0; pass < 2; pass++) {                          // pass 0 = normal rows, pass 1 = destructive rows
            final boolean destructivePass = (pass == 1);                 // true only on the second pass
            boolean dividerAdded = false;                                // tracks whether the divider was already inserted

            for (int i = 0; i < labels.length; i++) {                    // walk every option
                final int     value       = values[i];                   // this option's command value
                final String  label       = labels[i];                   // this option's display label
                final boolean destructive = "OFF".equalsIgnoreCase(label); // "OFF" options render as destructive
                if (destructive != destructivePass) continue;            // skip options not belonging to this pass

                if (destructivePass && !dividerAdded) {                  // first destructive row this pass
                    body.addView(_buildDivider(dp));                     // Hairline before the OFF section
                    dividerAdded = true;                                  // don't insert the divider again
                }

                boolean selected = !destructive && value == selectedValue; // highlight the currently active non-destructive option
                body.addView(_buildOption(label, destructive, rowFill, accent, selected, titleCol, () -> {
                    if (callback != null) callback.onPicked(value, label); // notify caller of the tapped option
                    if (popup != null) popup.dismiss();                   // close the popup after picking
                }));
            }
        }
        card.addView(body);                                              // add the option body to the card

        // Card frame
        GradientDrawable cardBg = new GradientDrawable();               // rounded card background
        cardBg.setColor(cardBgCol);                                     // fill with theme-resolved card color
        cardBg.setCornerRadius(16 * dp);                                 // uniform rounded corners
        cardBg.setStroke((int) (1 * dp), ThemeManager.getColor(ctx, R.color.stroke_line_color)); // thin themed border
        card.setBackground(cardBg);                                     // apply card background
        card.setClipToOutline(true);                                     // Keep header inside rounded corners

        int widthPx = (int) (CARD_WIDTH_DP * dp);                        // Fixed width for ALL popups

        popup = new PopupWindow(card, widthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true); // build focusable popup around the card
        popup.setOutsideTouchable(true);                                  // tapping outside dismisses the popup
        popup.setFocusable(true);                                         // popup can receive focus/back-press
        popup.setBackgroundDrawable(new ColorDrawable(0));                // transparent popup background (card supplies its own)
        popup.setElevation(16 * dp);                                      // shadow elevation for the popup

        // Fixed position for ALL chips: dead-center on screen
        try {
            popup.showAtLocation(anchor, Gravity.CENTER, 0, 0);          // show dead-center over the anchor's window
        } catch (WindowManager.BadTokenException e) {
            return; // activity finished in the gap between the checks above and here
        }

        _dimBehind(popup);                                                // dim the window behind the popup
        _animateIn(card);                                                 // play scale/fade entrance animation
    }

    /**
     * One tab of the tabbed popup: a heading plus its own option list.
     */
    public static final class Tab {                                    // one tab's title + option data
        final String   title;                                           // tab label shown on the strip (e.g. "MOTION")
        final String[] labels;                                          // option labels for this tab, parallel to values
        final int[]    values;                                          // command value per option, handed to the callback

        /**
         * Creates one tab's data.
         *
         * @param title  Tab label shown on the strip (e.g. "MOTION").
         * @param labels Option labels for this tab, parallel to values.
         * @param values Command value per option, handed to the callback.
         */
        public Tab(String title, String[] labels, int[] values) {      // stores this tab's title and option data
            this.title = title; this.labels = labels; this.values = values; // save all three fields
        }
    }

    /** Fired with the tab index alongside the picked option. */
    public interface OnTabOptionPicked {                                // callback fired when a tabbed-popup option is tapped
        void onPicked(int tabIndex, int value, String label);
    }

    /** Tab index reported when the fixed CANCEL action is used. */
    public static final int TAB_CANCEL = -1;                           // sentinel tab index for the pinned CANCEL action

    /**
     * Tabbed variant: one card, a scrollable tab strip across the top and
     * the selected tab's options below it. Replaces the old in-page chip
     * row, where picking a mode meant tapping a chip and then a second
     * popup. Everything lives in one surface now, and switching tabs only
     * swaps the body - the card never closes and reopens. CANCEL is
     * deliberately not a tab. Dropping a forced mode is the one action
     * wanted from any tab, and hiding it behind its own tab meant
     * navigating away from whatever you were looking at to reach it - so
     * it sits pinned below the option list instead, visible on every page.
     *
     * @param anchor    Any attached view, used only for the window token.
     * @param tabs      Tabs in display order.
     * @param activeTab Tab to open on, clamped into range.
     * @param callback  Fired with the tapped option, or with TAB_CANCEL when
     *                  the pinned CANCEL action is used; the popup closes after.
     * @returns void — displays the popup as a side effect.
     */
    public void showTabs(View anchor, Tab[] tabs, int activeTab, OnTabOptionPicked callback) { // shows tabbed option popup with pinned CANCEL
        if (tabs == null || tabs.length == 0) return;                   // nothing to show without tabs
        // Guards against WindowManager.BadTokenException if the anchor's
        // activity finished (or the view detached) before this ran - see
        // ColorWheelPopup.show() for the full explanation.
        if (anchor.getWindowToken() == null) return;                   // anchor is detached, can't show safely
        if (ctx instanceof Activity) {                                  // context is an Activity, can check lifecycle state
            Activity act = (Activity) ctx;                              // cast for lifecycle checks
            if (act.isFinishing() || act.isDestroyed()) return;         // activity is going away, don't show
        }

        final float dp = ctx.getResources().getDisplayMetrics().density; // density for dp-to-px conversions
        // accent is the SOLID theme accent - skbar_settings_title. The old code
        // read tab_active_tint here, which is a ~10% alpha wash; used as a fill
        // it left the header nearly transparent and the title unreadable. That
        // is theme-wide, so it looked fine only on the copper theme it was
        // eyeballed against and broke on every other one.
        final int accent    = ThemeManager.getColor(ctx, R.color.skbar_settings_title); // solid theme accent, used as the header/tab fill
        final int onAccent  = _idealInk(accent);          // black or white, whichever reads on accent
        final int titleCol  = accent;                                    // title/divider color matches the accent
        final int dimCol    = ThemeManager.getColor(ctx, R.color.skbar_section_text_color); // muted color for unselected tab labels
        final int cardBgCol = ThemeManager.getColor(ctx, R.color.skbar_whole_settings); // theme-resolved card background color
        final int rowFill   = _blend(cardBgCol, 0xFFFFFFFF, 0.07f);      // slightly lifted row surface
        final int selected  = Math.max(0, Math.min(activeTab, tabs.length - 1)); // clamp the requested active tab into range

        LinearLayout card = new LinearLayout(ctx);                     // root vertical card container
        card.setOrientation(LinearLayout.VERTICAL);                    // stack title/strip/bar/body/footer vertically

        // Title, on the accent band
        TextView title = new TextView(ctx);                             // "TEST MODE" title text view
        title.setText("TEST MODE");                                      // fixed title text for the tabbed variant
        title.setAllCaps(true);                                          // force uppercase display
        title.setLetterSpacing(0.14f);                                   // wide letter spacing for title style
        title.setTypeface(null, Typeface.BOLD);                          // bold title text
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);              // title text size, sp
        title.setTextColor(onAccent);                      // black or white, picked to read on the band
        title.setGravity(Gravity.CENTER);                                // center title text
        title.setPadding(0, (int) (11 * dp), 0, (int) (9 * dp));        // vertical padding around title text
        GradientDrawable titleBg = new GradientDrawable();               // rounded-top title band background
        titleBg.setColor(accent);          // solid accent - the header band
        float tr = 16 * dp;                                              // corner radius in px
        titleBg.setCornerRadii(new float[]{tr, tr, tr, tr, 0, 0, 0, 0}); // round only the top two corners
        title.setBackground(titleBg);                                    // apply title background
        card.addView(title);                                             // add title to card

        // Tab strip: fills the card width, one equal share per tab
        // Weighted rather than scrolling - with this many tabs everything fits,
        // and a strip that ends short of the card edge looks unfinished. Sits
        // on the same accent band as the title, squared off since the title
        // already rounds the top.
        final TextView[] tabViews = new TextView[tabs.length];          // per-tab TextView references, for repainting
        LinearLayout strip = new LinearLayout(ctx);                     // horizontal container for tab buttons
        strip.setOrientation(LinearLayout.HORIZONTAL);                  // lay tabs out left to right
        strip.setGravity(Gravity.CENTER_VERTICAL);                      // vertically center tab content
        strip.setWeightSum(tabs.length);                                 // total weight equals tab count, for equal shares
        strip.setPadding((int) (5 * dp), 0, (int) (5 * dp), (int) (6 * dp)); // strip inner padding
        strip.setBackgroundColor(accent); // same solid band as the title
        card.addView(strip);                                             // add tab strip to card

        // Thin seam between the copper band and the body.
        View bar = new View(ctx);                                       // thin divider bar under the tab strip
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (2 * dp))); // full width, 2dp tall
        bar.setBackgroundColor(titleCol);                                 // divider color matches title/accent color
        card.addView(bar);                                               // add divider to card

        // Body: rebuilt in place whenever the tab changes
        final LinearLayout body = new LinearLayout(ctx);               // vertical container for the active tab's option rows
        body.setOrientation(LinearLayout.VERTICAL);                    // stack rows vertically
        body.setPadding((int) (12 * dp), (int) (10 * dp), (int) (12 * dp), (int) (12 * dp)); // body inner padding

        final int[] current = {selected};                               // mutable current-tab-index holder (for lambdas)

        final Runnable[] paintTabs = new Runnable[1];                   // mutable holder for the tab-repaint closure
        paintTabs[0] = () -> {                                           // repaints every tab's selected/unselected look
            for (int i = 0; i < tabViews.length; i++) {                  // walk every tab view
                boolean on = (i == current[0]);                          // whether this tab is currently active
                // All derived from the live theme, so it holds on any accent.
                // Selected: chip FILLED with the accent, labelled in the ink
                //   that reads on it. Accent-as-text on the dark panel failed on
                //   darker accents (crimson/violet ~3:1); accent-as-fill does not.
                // Unselected: chip lightly lifted from the panel, dim label -
                //   clearly a tab, clearly not the current one.
                int unselFill = _blend(cardBgCol, 0xFFFFFFFF, 0.10f);    // slightly lifted fill for unselected tabs
                tabViews[i].setTextColor(on ? _idealInk(accent) : dimCol); // ink that reads on accent if selected, dim otherwise
                GradientDrawable bg = new GradientDrawable();             // this tab's chip background
                bg.setCornerRadius(9 * dp);                               // rounded tab chip corners
                bg.setColor(on ? accent : unselFill);                    // filled with accent if selected, lifted fill otherwise
                bg.setStroke((int) (1 * dp), on ? 0x00000000 : _blend(cardBgCol, 0xFFFFFFFF, 0.20f)); // no border if selected, faint border otherwise
                tabViews[i].setBackground(bg);                            // apply the repainted background
            }
        };

        final Runnable[] fillBody = new Runnable[1];                    // mutable holder for the body-rebuild closure
        fillBody[0] = () -> {                                            // rebuilds the body for the currently active tab
            body.removeAllViews();                                       // clear the previous tab's rows
            Tab t = tabs[current[0]];                                    // the currently active tab's data

            // Same two-pass rule as show(): "OFF" always lands in the divided
            // destructive section at the bottom, whatever order it arrives in.
            for (int pass = 0; pass < 2; pass++) {                       // pass 0 = normal rows, pass 1 = destructive rows
                final boolean destructivePass = (pass == 1);              // true only on the second pass
                boolean dividerAdded = false;                             // tracks whether the divider was already inserted

                for (int i = 0; i < t.labels.length; i++) {               // walk every option in the active tab
                    final int     value       = t.values[i];              // this option's command value
                    final String  label       = t.labels[i];              // this option's display label
                    final boolean destructive = "OFF".equalsIgnoreCase(label); // "OFF" options render as destructive
                    if (destructive != destructivePass) continue;        // skip options not belonging to this pass

                    if (destructivePass && !dividerAdded) {               // first destructive row this pass
                        body.addView(_buildDivider(dp));                  // insert divider before the OFF section
                        dividerAdded = true;                              // don't insert the divider again
                    }
                    body.addView(_buildOption(label, destructive, rowFill, accent, false, 0, () -> {
                        if (callback != null) callback.onPicked(current[0], value, label); // notify caller with tab index + option
                        if (popup != null) popup.dismiss();                // close the popup after picking
                    }));
                }
            }
        };

        for (int i = 0; i < tabs.length; i++) {                         // build one tab button per Tab entry
            TextView tab = new TextView(ctx);                           // this tab's button text view
            tab.setText(tabs[i].title);                                  // set the tab's label text
            tab.setAllCaps(true);                                        // force uppercase display
            tab.setTypeface(null, Typeface.BOLD);                        // bold tab label
            tab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);            // tab text size, sp
            tab.setTypeface(null, Typeface.BOLD);                        // (redundant) bold tab label
            tab.setGravity(Gravity.CENTER);                              // center tab label text
            tab.setMaxLines(1);                                           // keep tab label to one line
            tab.setEllipsize(android.text.TextUtils.TruncateAt.END);    // truncate overflowing labels with an ellipsis
            tab.setPadding((int) (3 * dp), (int) (7 * dp), (int) (3 * dp), (int) (7 * dp)); // tab chip inner padding

            // 0dp + weight: each tab takes an equal slice of the full width
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);      // zero base width, equal weight share
            lp.setMargins((int) (2 * dp), 0, (int) (2 * dp), 0);        // small horizontal gap between tabs
            tab.setLayoutParams(lp);                                     // apply layout params

            final int idx = i;                                           // effectively-final tab index for the click lambda
            tab.setOnClickListener(v -> {                                // tapping a tab switches the active tab
                if (current[0] == idx) return;                           // already on this tab, nothing to do
                current[0] = idx;                                        // update active tab index
                paintTabs[0].run();                                       // repaint tab selection states
                fillBody[0].run();                                        // rebuild the body for the new tab
            });

            tabViews[i] = tab;                                            // remember this tab view for later repainting
            strip.addView(tab);                                           // add tab to the strip
        }
        paintTabs[0].run();                                               // initial paint of tab selection states
        fillBody[0].run();                                                // initial fill of the body for the starting tab
        card.addView(body);                                               // add body to card

        // Pinned CANCEL - always reachable, never scrolls out with the tab body
        card.addView(_buildDivider(dp));                                 // divider above the pinned footer
        LinearLayout footer = new LinearLayout(ctx);                     // container for the pinned CANCEL action
        footer.setOrientation(LinearLayout.VERTICAL);                    // single-row vertical container
        footer.setPadding((int) (12 * dp), (int) (6 * dp), (int) (12 * dp), (int) (12 * dp)); // footer inner padding
        footer.addView(_buildOption("CANCEL", true, rowFill, accent, false, 0, () -> {
            if (callback != null) callback.onPicked(TAB_CANCEL, 0, "CANCEL"); // notify caller with the CANCEL sentinel
            if (popup != null) popup.dismiss();                          // close the popup after cancelling
        }));
        card.addView(footer);                                            // add pinned footer to card

        GradientDrawable cardBg = new GradientDrawable();                // rounded card background
        cardBg.setColor(cardBgCol);                                      // fill with theme-resolved card color
        cardBg.setCornerRadius(16 * dp);                                  // uniform rounded corners
        cardBg.setStroke((int) (1 * dp), ThemeManager.getColor(ctx, R.color.stroke_line_color)); // thin themed border
        card.setBackground(cardBg);                                      // apply card background
        card.setClipToOutline(true);                                     // clip content to the rounded outline

        popup = new PopupWindow(card, (int) (TABS_WIDTH_DP * dp),
                LinearLayout.LayoutParams.WRAP_CONTENT, true);           // build focusable popup, wider for the tab strip
        popup.setOutsideTouchable(true);                                  // tapping outside dismisses the popup
        popup.setFocusable(true);                                         // popup can receive focus/back-press
        popup.setBackgroundDrawable(new ColorDrawable(0));                // transparent popup background (card supplies its own)
        popup.setElevation(16 * dp);                                      // shadow elevation for the popup
        try {
            popup.showAtLocation(anchor, Gravity.CENTER, 0, 0);          // show dead-center over the anchor's window
        } catch (WindowManager.BadTokenException e) {
            return; // activity finished in the gap between the checks above and here
        }

        _dimBehind(popup);                                                // dim the window behind the popup
        _animateIn(card);                                                 // play scale/fade entrance animation
    }

    /**
     * Builds one tappable full-width option row. Normal rows: filled
     * lifted surface with a subtle stroke. Destructive rows ("OFF"):
     * transparent fill, soft-red outline and text.
     *
     * @param label        Text shown on the row.
     * @param destructive  Styles the row as the outlined danger action.
     * @param rowFill      Fill color for normal rows.
     * @param accent       Theme accent, used for the tap flash.
     * @param selected     True to render this row as the currently active
     *                     pick (solid selectedFill, instead of the plain lifted fill).
     * @param selectedFill Solid fill color for the selected row (e.g. titleCol).
     * @param onTap        Runnable fired on tap (callback + dismiss).
     * @returns The built, clickable row view.
     */
    private View _buildOption(String label, boolean destructive, int rowFill, int accent,
                               boolean selected, int selectedFill, Runnable onTap) { // builds one tappable option row
        float dp = ctx.getResources().getDisplayMetrics().density;      // density for dp-to-px conversions
        int colorDanger = ThemeManager.getColor(ctx, R.color.color_danger_soft); // theme-resolved destructive text/border color
        int transparent = ThemeManager.getColor(ctx, R.color.color_transparent); // fully transparent color resource

        TextView tv = new TextView(ctx);                                // this option's row text view
        tv.setText(label);                                               // set the option's display label
        tv.setAllCaps(true);                                             // force uppercase display
        tv.setLetterSpacing(0.06f);                                      // slight letter spacing for row label style
        tv.setTypeface(null, Typeface.BOLD);                             // bold row label
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);                 // row text size, sp
        tv.setSingleLine(true);                                          // keep the label on one line
        tv.setTextColor(destructive ? colorDanger
                                    : selected ? _idealInk(selectedFill)
                                    : ThemeManager.getColor(ctx, R.color.skbar_settings_title)); // color depends on destructive/selected/normal state
        tv.setGravity(Gravity.CENTER);                                   // center row label text
        tv.setPadding((int) (14 * dp), (int) (9 * dp), (int) (14 * dp), (int) (9 * dp)); // row inner padding
        tv.setClickable(true);                                           // make the row tappable
        tv.setFocusable(true);                                           // allow the row to receive focus

        GradientDrawable bg = new GradientDrawable();                    // this row's background drawable
        bg.setCornerRadius(10 * dp);                                     // rounded row corners
        if (destructive) {                                                // this is the "OFF" destructive row style
            bg.setColor(transparent);                                     // Transparent - outlined action
            bg.setStroke((int) (1 * dp), colorDanger);                   // soft-red outline
        } else if (selected) {                                            // this row is the currently active pick
            bg.setColor(selectedFill);                                   // Solid fill - marks the current pick
            bg.setStroke((int) (1 * dp), transparent);                   // no visible border needed on a filled row
        } else {                                                          // plain unselected normal row
            bg.setColor(rowFill);                                        // Lifted surface fill
            bg.setStroke((int) (1 * dp), ThemeManager.getColor(ctx, R.color.skbar_track_color)); // subtle track-colored border
        }
        tv.setBackground(bg);                                            // apply the row background

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        lp.setMargins(0, (int) (4 * dp), 0, (int) (4 * dp));            // vertical spacing between rows
        tv.setLayoutParams(lp);                                          // apply layout params

        tv.setOnClickListener(v -> {                                     // tapping the row flashes feedback then fires onTap
            // Selected feedback: full accent (or danger) flash before dismissing
            GradientDrawable sel = (GradientDrawable) tv.getBackground().mutate(); // mutate to avoid affecting shared state
            sel.setColor(destructive ? (colorDanger & 0x33FFFFFF) : accent); // flash danger-tint or accent color
            onTap.run();                                                  // run the caller-supplied tap action
        });

        return tv;                                                        // return the finished row view
    }

    /**
     * Builds the hairline divider between the normal options and the "OFF"
     * section.
     *
     * @param dp Display density factor.
     * @returns The divider view.
     */
    private View _buildDivider(float dp) {                              // builds a thin themed divider line
        View line = new View(ctx);                                      // the divider view
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (1 * dp)); // full width, 1dp tall
        lp.setMargins(0, (int) (8 * dp), 0, (int) (8 * dp));            // vertical spacing above/below divider
        line.setLayoutParams(lp);                                        // apply layout params
        line.setBackgroundColor(ThemeManager.getColor(ctx, R.color.stroke_line_color)); // theme-resolved divider color
        return line;                                                     // return the finished divider view
    }

    /**
     * Picks black or white text for a background, by perceived luminance.
     * Used so the header band and tab chips stay legible whatever the theme
     * accent is - a hardcoded ink only works for the one accent it was
     * chosen against.
     *
     * @param bg Background colour, ARGB (alpha ignored).
     * @returns 0xFF111111 on light backgrounds, 0xFFF3ECE2 on dark ones.
     */
    private int _idealInk(int bg) {                                     // picks legible ink color for a given background
        int r = (bg >> 16) & 0xFF, g = (bg >> 8) & 0xFF, b = bg & 0xFF;  // extract RGB components
        int luma = (r * 299 + g * 587 + b * 114) / 1000;                 // perceived luminance (ITU-R BT.601 weights)
        return (luma > 128) ? 0xFF111111 : 0xFFF3ECE2;                   // dark ink on light bg, light ink on dark bg
    }

    /**
     * Linear ARGB blend from a toward b by t (0..1).
     *
     * @param a Start color.
     * @param b Target color.
     * @param t Blend factor, 0 returns {@code a}, 1 returns {@code b}.
     * @returns The blended ARGB color.
     */
    private int _blend(int a, int b, float t) {                         // linearly blends two ARGB colors
        int aA = (a >> 24) & 0xFF, aR = (a >> 16) & 0xFF, aG = (a >> 8) & 0xFF, aB = a & 0xFF; // decompose color a's channels
        int bA = (b >> 24) & 0xFF, bR = (b >> 16) & 0xFF, bG = (b >> 8) & 0xFF, bB = b & 0xFF; // decompose color b's channels
        return ((int) (aA + (bA - aA) * t) << 24)                        // blended alpha channel
             | ((int) (aR + (bR - aR) * t) << 16)                        // blended red channel
             | ((int) (aG + (bG - aG) * t) << 8)                         // blended green channel
             |  (int) (aB + (bB - aB) * t);                              // blended blue channel
    }

    /**
     * Dims the window behind the popup card (dialog-style backdrop).
     *
     * @param p The shown PopupWindow whose backdrop gets dimmed.
     * @returns void — updates the popup's window layout params as a side effect.
     */
    private void _dimBehind(PopupWindow p) {                            // applies the FLAG_DIM_BEHIND window flag
        View root = p.getContentView().getRootView();                   // popup's root view, holds the window layout params
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE); // system window manager service
        if (wm == null || !(root.getLayoutParams() instanceof WindowManager.LayoutParams)) return; // can't dim without a real window
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) root.getLayoutParams(); // cast to window layout params
        lp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;          // enable dim-behind flag
        lp.dimAmount = DIM_AMOUNT;                                        // set dim strength
        wm.updateViewLayout(root, lp);                                    // apply updated layout params
    }

    /**
     * Dialog-style entrance: quick scale-up + fade-in of the card.
     *
     * @param card The card view to animate.
     * @returns void — starts an animation as a side effect.
     */
    private void _animateIn(View card) {                                // scale+fade entrance animation
        card.setScaleX(0.88f);                                           // start slightly shrunk horizontally
        card.setScaleY(0.88f);                                           // start slightly shrunk vertically
        card.setAlpha(0f);                                                // start fully transparent
        card.animate()
            .scaleX(1f).scaleY(1f).alpha(1f)                             // animate to full size/opacity
            .setDuration(160)                                             // over 160ms
            .setInterpolator(new DecelerateInterpolator())               // decelerating easing
            .start();                                                     // begin the animation
    }
}

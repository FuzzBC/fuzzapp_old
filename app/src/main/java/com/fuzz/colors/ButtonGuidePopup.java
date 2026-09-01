package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.app.Activity;                                          // used to check finishing/destroyed state before showing
import android.content.Context;                                       // Android context for resources, services, prefs
import android.graphics.Typeface;                                     // bold typeface for headers/labels
import android.graphics.drawable.ColorDrawable;                       // transparent PopupWindow background
import android.graphics.drawable.GradientDrawable;                    // rounded card/header backgrounds
import android.util.DisplayMetrics;                                   // screen height for the scroll cap calculation
import android.util.TypedValue;                                       // sp-unit text size helper
import android.view.Gravity;                                          // header/close text and popup placement
import android.view.View;                                             // generic view type (anchor, divider bars)
import android.view.WindowManager;                                    // dim-behind flag and BadTokenException handling
import android.widget.LinearLayout;                                   // vertical layout container for card/rows
import android.widget.PopupWindow;                                    // the popup window itself
import android.widget.ScrollView;                                     // scrollable wrapper for the section list
import android.widget.TextView;                                       // header/label/body text views

/**
 * File:        ButtonGuidePopup.java
 * Description: Read-only reference card opened from the settings footer's
 *              INFO button (left of RESET - see
 *              SettingsManager._setupButtons()). Lists every button in the
 *              app that does something on tap AND on long-press/hold,
 *              grouped by the screen area it lives on - most of these
 *              long-press actions have no other visual hint that they
 *              exist. Same "accent header bar over a rounded card" language
 *              as TestModePopup/DiffuserUsagePopup, just a single
 *              scrollable body instead of tappable option rows - this card
 *              has nothing to pick, only to read, so it opens dead-center,
 *              dimmed, and closes on a tap outside or on the CLOSE row at
 *              the bottom. Keep this in sync by hand whenever a
 *              click/long-click listener is added, removed, or changed
 *              elsewhere in the app - there is no way to derive this list
 *              from the code automatically.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class ButtonGuidePopup {                                       // static reference card listing every button's tap/hold behavior

    private static final int CARD_WIDTH_DP = 300;                     // fixed card width, dp
    private static final float DIM_AMOUNT = 0.45f;                    // background dim strength while popup is open

    /** One row: a button/area name plus what tap and (optionally) hold do. */
    private static final class Row {                                  // one documented button/area entry
        final String label, tap, hold;                                 // area name, tap description (nullable), hold description (nullable)
        Row(String label, String tap, String hold) { this.label = label; this.tap = tap; this.hold = hold; } // stores the three row fields
    }

    /** One section: a header plus its rows. */
    private static final class Section {                              // one titled group of Row entries
        final String title;                                            // section header text (e.g. "LED / COLOR PAGE")
        final Row[] rows;                                               // rows belonging to this section
        Section(String title, Row... rows) { this.title = title; this.rows = rows; } // stores title and row list
    }

    // Reference data: one Section per screen area, each listing every button's tap/hold behavior.
    // Row text is self-descriptive by design - see file header for the hand-sync policy.
    private static final Section[] SECTIONS = new Section[]{
        new Section("CONNECTION",
            new Row("Status label (top, \"CONNECTING…\"/host text)", null,
                    "Force a fresh reconnect attempt now, instead of waiting for the next auto-retry. Hold ~5s longer to (re)send MQTT cloud credentials, or open that entry dialog if none are saved yet."),
            new Row("V: build-number label", "Show the changelog (\"What's new\").", null)
        ),
        new Section("STATUS BADGES",
            new Row("AmbientMode icon (2x2 status grid)", "Enable AmbientMode (only while status reads READY).",
                    "Disable AmbientMode (only while it's ON)."),
            new Row("Diffuser refill badge", null, "Open the diffuser usage/Parfum popup, refreshed with the live remaining %.")
        ),
        new Section("LED / COLOR PAGE",
            new Row("Individual LED cell", "Toggle that LED's selection (ignored while Ambilight is on).",
                    "Copy that LED's current color into the R/G/B fields."),
            new Row("Heartbeat pattern strip", "Toggle its selection (ignored while Ambilight is on).",
                    "Copy its color into the R/G/B fields."),
            new Row("SELECT ALL / DESELECT ALL", "Select or clear every LED (ignored while Ambilight is on).", null),
            new Row("LEDs OFF", "Send black (off) to the currently selected LEDs.", null),
            new Row("SEND (custom RGB)", "Push the typed R/G/B values to the selected LEDs.", null),
            new Row("R / G / B value field", "Open a slider popup for just that channel.", null),
            new Row("Color picker (wheel icon)", "Open the full color-wheel dialog.", null),
            new Row("Dual-color random swatch", "Apply the shown pair, then roll a new random pair.",
                    "Open the color wheel to hand-dial the random pair."),
            new Row("Saved dual-color swatch", "Apply that saved pair.", "Delete that saved entry."),
            new Row("SAVE DUAL COLORS", "Save the current pair of selected LEDs' colors to the list.", null),
            new Row("Brightness − / +", "Step brightness down/up by one.", null)
        ),
        new Section("SETTINGS FOOTER",
            new Row("RESET", "Show a reminder to hold instead.", "Reset all settings to default (after a ~1.5s hold)."),
            new Row("ENABLE / DISABLE", "Show a reminder to hold instead.", "Toggle the LED strip enabled/disabled (after a ~0.5s hold)."),
            new Row("THEME", "Open the theme picker.", null),
            new Row("BG", "Pick a background image/GIF.", "Open the folder picker (SAF) to grant persistent background access."),
            new Row("TEST", "Open the Test Mode popup.", null)
        ),
        new Section("TELNET / DEBUG CONSOLE",
            new Row("Floating \">_\" launcher", "Open the diffuser telnet console window.", null),
            new Row("Console window ✕", "Close the console window.", null),
            new Row("Title bar", "Drag to move the window.", null)
        ),
        new Section("PAGE NAVIGATION",
            new Row("TERM / LEDS / SET", "Switch to that page.", null),
            new Row("DUAL COLOR (footer)", "Open the Dual Color popup.", null)
        ),
    };

    private final Context ctx;                                        // owning context, used for resources/theming/services
    private PopupWindow popup;                                        // the currently shown popup instance, if any

    /**
     * Creates the popup helper bound to a context.
     *
     * @param ctx Android context used for resources, theming, and services.
     */
    public ButtonGuidePopup(Context ctx) {                            // stores the owning context
        this.ctx = ctx;                                                // save context for later use in show()
    }

    /**
     * Builds and shows the reference card, dead-center and dimmed.
     *
     * @param anchor Any attached view - used only as the window token; the
     *               card always opens dead-center.
     * @returns void — displays the popup as a side effect.
     */
    public void show(View anchor) {                                   // builds and displays the button-guide card
        // Guards against WindowManager.BadTokenException if the anchor's
        // activity finished (or the view detached) before this ran - see
        // ColorWheelPopup.show() for the full explanation.
        if (anchor.getWindowToken() == null) return;                   // anchor is detached, can't show safely
        if (ctx instanceof Activity) {                                  // context is an Activity, can check lifecycle state
            Activity act = (Activity) ctx;                              // cast for lifecycle checks
            if (act.isFinishing() || act.isDestroyed()) return;         // activity is going away, don't show
        }

        float dp = ctx.getResources().getDisplayMetrics().density;      // density for dp-to-px conversions below
        int titleCol  = ThemeManager.getColor(ctx, R.color.skbar_settings_title); // theme-resolved title/header text color
        int cardBgCol = ThemeManager.getColor(ctx, R.color.skbar_whole_settings); // theme-resolved card background color
        int accent    = ThemeManager.getColor(ctx, R.color.tab_active_tint); // theme-resolved header bar accent color
        int labelCol  = ThemeManager.getColor(ctx, R.color.text_default); // theme-resolved row label text color
        int bodyCol   = ThemeManager.getColor(ctx, R.color.skbar_upper_text); // theme-resolved "Tap:" body text color
        int sectionCol = ThemeManager.getColor(ctx, R.color.skbar_section_text_color); // theme-resolved "Hold:" body text color

        LinearLayout card = new LinearLayout(ctx);                     // root vertical card container
        card.setOrientation(LinearLayout.VERTICAL);                    // stack header/body/close vertically

        // Accent header bar
        TextView header = new TextView(ctx);                           // "BUTTON GUIDE" header text view
        header.setText("BUTTON GUIDE");                                 // header label text
        header.setAllCaps(true);                                        // force uppercase display
        header.setLetterSpacing(0.14f);                                 // wide letter spacing for header style
        header.setTypeface(null, Typeface.BOLD);                        // bold header text
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);             // header text size, sp
        header.setTextColor(titleCol);                                  // theme-resolved header text color
        header.setGravity(Gravity.CENTER);                              // center header text
        header.setPadding(0, (int) (12 * dp), 0, (int) (12 * dp));      // vertical padding around header text
        GradientDrawable headerBg = new GradientDrawable();             // rounded-top header background
        headerBg.setColor(accent);                                      // fill header with accent color
        float r = 16 * dp;                                              // corner radius in px
        headerBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});   // round only the top two corners
        header.setBackground(headerBg);                                 // apply header background
        card.addView(header);                                           // add header to card

        View bar = new View(ctx);                                      // thin divider bar under the header
        bar.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (int) (2 * dp))); // full width, 2dp tall
        bar.setBackgroundColor(titleCol);                                // divider color matches title color
        card.addView(bar);                                              // add divider to card

        // Scrollable body: one block per section
        LinearLayout body = new LinearLayout(ctx);                     // vertical container for all sections
        body.setOrientation(LinearLayout.VERTICAL);                    // stack sections vertically
        body.setPadding((int) (14 * dp), (int) (10 * dp), (int) (14 * dp), (int) (6 * dp)); // body inner padding

        for (Section section : SECTIONS) {                              // walk every reference section
            TextView sectionHeader = new TextView(ctx);                 // section title text view
            sectionHeader.setText(section.title);                       // section header text
            sectionHeader.setAllCaps(true);                             // force uppercase display
            sectionHeader.setLetterSpacing(0.10f);                      // wide letter spacing for section headers
            sectionHeader.setTypeface(null, Typeface.BOLD);             // bold section header
            sectionHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);  // section header text size, sp
            sectionHeader.setTextColor(titleCol);                       // theme-resolved header color
            sectionHeader.setAlpha(0.9f);                                // slightly translucent for visual hierarchy
            LinearLayout.LayoutParams sectionLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
            sectionLp.setMargins(0, (int) (10 * dp), 0, (int) (4 * dp)); // spacing above/below section header
            sectionHeader.setLayoutParams(sectionLp);                   // apply layout params
            body.addView(sectionHeader);                                 // add section header to body

            for (Row row : section.rows) {                               // walk every row in this section
                body.addView(_buildRow(row, dp, labelCol, bodyCol, sectionCol)); // build and add this row's block
            }
        }
        card.addView(_wrapScroll(body, dp));                            // wrap body in a height-capped scroll view, add to card

        // CLOSE row
        TextView close = new TextView(ctx);                             // "CLOSE" footer text view
        close.setText("CLOSE");                                          // close label text
        close.setAllCaps(true);                                          // force uppercase display
        close.setLetterSpacing(0.10f);                                   // wide letter spacing to match section headers
        close.setTypeface(null, Typeface.BOLD);                          // bold close label
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);               // close text size, sp
        close.setTextColor(titleCol);                                    // theme-resolved close text color
        close.setGravity(Gravity.CENTER);                                // center close text
        close.setClickable(true);                                        // make close row tappable
        close.setFocusable(true);                                        // allow close row to receive focus
        close.setPadding(0, (int) (12 * dp), 0, (int) (12 * dp));        // vertical padding around close text
        View closeDivider = new View(ctx);                               // divider above the close row
        closeDivider.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (int) (1 * dp))); // full width, 1dp tall
        closeDivider.setBackgroundColor(ThemeManager.getColor(ctx, R.color.stroke_line_color)); // theme-resolved divider color
        card.addView(closeDivider);                                     // add close divider to card
        close.setOnClickListener(v -> { if (popup != null) popup.dismiss(); }); // tapping CLOSE dismisses the popup
        card.addView(close);                                             // add close row to card

        // Card frame
        GradientDrawable cardBg = new GradientDrawable();               // rounded card background
        cardBg.setColor(cardBgCol);                                     // fill with theme-resolved card color
        cardBg.setCornerRadius(16 * dp);                                 // uniform rounded corners
        cardBg.setStroke((int) (1 * dp), ThemeManager.getColor(ctx, R.color.stroke_line_color)); // thin themed border
        card.setBackground(cardBg);                                     // apply card background
        card.setClipToOutline(true);                                    // clip content to the rounded outline

        int widthPx = (int) (CARD_WIDTH_DP * dp);                       // fixed card width in px

        popup = new PopupWindow(card, widthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true); // build focusable popup around the card
        popup.setOutsideTouchable(true);                                 // tapping outside dismisses the popup
        popup.setFocusable(true);                                        // popup can receive focus/back-press
        popup.setBackgroundDrawable(new ColorDrawable(0));               // transparent popup background (card supplies its own)
        popup.setElevation(16 * dp);                                     // shadow elevation for the popup
        try {
            popup.showAtLocation(anchor, Gravity.CENTER, 0, 0);          // show dead-center over the anchor's window
        } catch (WindowManager.BadTokenException e) {
            return; // activity finished in the gap between the checks above and here
        }

        _dimBehind(popup);                                               // dim the window behind the popup
        _animateIn(card);                                                // play scale/fade entrance animation
    }

    /**
     * Wraps the section list in a ScrollView capped at ~65% of screen
     * height, so a tall guide scrolls instead of overflowing off-screen.
     *
     * @param body The fully-built section list container.
     * @param dp   Display density for px conversion.
     * @returns A ScrollView containing {@code body}, height-capped.
     */
    private ScrollView _wrapScroll(LinearLayout body, float dp) {       // caps section list height with a ScrollView
        ScrollView scroll = new ScrollView(ctx);                        // scroll container for the section list
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();     // screen metrics for height cap calculation
        int maxHeight = (int) (dm.heightPixels * 0.65f);                // cap at 65% of screen height
        scroll.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxHeight)); // full width, capped height
        scroll.addView(body);                                            // place section list inside the scroll view
        return scroll;                                                   // return the wrapped scroll view
    }

    /**
     * Builds one "LABEL — Tap: ... / Hold: ..." block for a single row.
     *
     * @param row        The row data to render.
     * @param dp         Display density for px conversion.
     * @param labelCol   Theme-resolved label text color.
     * @param bodyCol    Theme-resolved "Tap:" body text color.
     * @param sectionCol Theme-resolved "Hold:" body text color.
     * @returns A LinearLayout containing the label and its tap/hold lines.
     */
    private LinearLayout _buildRow(Row row, float dp, int labelCol, int bodyCol, int sectionCol) { // builds one row's label+tap+hold block
        LinearLayout wrap = new LinearLayout(ctx);                      // vertical container for this row
        wrap.setOrientation(LinearLayout.VERTICAL);                     // stack label/tap/hold vertically
        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        wrapLp.setMargins(0, 0, 0, (int) (7 * dp));                     // bottom margin separating rows
        wrap.setLayoutParams(wrapLp);                                    // apply layout params

        TextView label = new TextView(ctx);                             // row label text view
        label.setText(row.label);                                        // set the button/area name
        label.setTypeface(null, Typeface.BOLD);                          // bold label text
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);            // label text size, sp
        label.setTextColor(labelCol);                                    // theme-resolved label color
        wrap.addView(label);                                              // add label to row

        if (row.tap != null) {                                           // this row documents a tap action
            TextView tap = new TextView(ctx);                            // "Tap: ..." text view
            tap.setText("Tap: " + row.tap);                               // prefix with "Tap: "
            tap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);          // tap text size, sp
            tap.setTextColor(bodyCol);                                    // theme-resolved tap body color
            tap.setPadding((int) (4 * dp), (int) (2 * dp), 0, 0);        // small inset padding
            wrap.addView(tap);                                            // add tap line to row
        }
        if (row.hold != null) {                                          // this row documents a hold action
            TextView hold = new TextView(ctx);                           // "Hold: ..." text view
            hold.setText("Hold: " + row.hold);                            // prefix with "Hold: "
            hold.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);         // hold text size, sp
            hold.setTextColor(sectionCol);                                // theme-resolved hold body color
            hold.setPadding((int) (4 * dp), (int) (2 * dp), 0, 0);       // small inset padding
            wrap.addView(hold);                                           // add hold line to row
        }
        return wrap;                                                      // return the finished row block
    }

    /**
     * Dims the window behind the popup while it is showing.
     *
     * @param p The popup window to dim behind.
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
     * Plays a scale + fade entrance animation on the card.
     *
     * @param card The card view to animate in.
     * @returns void — starts an animation as a side effect.
     */
    private void _animateIn(View card) {                                // scale+fade entrance animation
        card.setScaleX(0.88f);                                           // start slightly shrunk horizontally
        card.setScaleY(0.88f);                                           // start slightly shrunk vertically
        card.setAlpha(0f);                                                // start fully transparent
        card.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(160).start(); // animate to full size/opacity over 160ms
    }
}

package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.animation.Animator;                                    // animation lifecycle callbacks for the hold-to-refill fill
import android.animation.AnimatorListenerAdapter;                     // convenience listener base for the hold animation
import android.animation.ValueAnimator;                               // drives the hold-to-refill fill progress
import android.app.Activity;                                          // used to check finishing/destroyed state before showing
import android.content.Context;                                       // Android context for resources/services/prefs
import android.graphics.Typeface;                                     // bold typeface for headers/labels
import android.graphics.drawable.ColorDrawable;                       // transparent PopupWindow background
import android.graphics.drawable.GradientDrawable;                    // rounded card/row/chip/button backgrounds
import android.util.TypedValue;                                       // sp-unit text size helper
import android.view.Gravity;                                          // text alignment and popup placement
import android.view.MotionEvent;                                      // touch handling for the hold-to-refill button
import android.view.View;                                             // generic view type (dividers, anchor)
import android.view.WindowManager;                                    // BadTokenException handling and dim-behind flag
import android.view.animation.DecelerateInterpolator;                 // entrance animation easing
import android.view.animation.LinearInterpolator;                     // linear easing for the hold-to-refill fill
import android.widget.FrameLayout;                                    // stacked container for the refill button's fill overlay
import android.widget.LinearLayout;                                   // vertical/horizontal layout containers
import android.widget.PopupWindow;                                    // the popup window itself
import android.widget.SeekBar;                                        // Parfum minutes slider
import android.widget.TextView;                                       // header/label/stat/button text views

/**
 * File:        DiffuserUsagePopup.java
 * Description: Long-press dialog for the top-left diffuser refill badge: an
 *              estimated remaining time until the next refill (same
 *              rolling-average data already driving the badge's percent and
 *              fill bar, see StatusManager.applyDiffuserUsage()), plus
 *              every other diffuser action - manual refill and Parfum mode
 *              - in one place.
 *
 *              Layout (same card language as ParfumPopup/TestModePopup -
 *              accent header bar on a rounded card, dimmed backdrop,
 *              centered, scale/fade entrance):
 *                [ DIFFUSER REFILL ]            &lt;- accent header
 *                ~2h 15m REMAINING              &lt;- big estimate line
 *                64% of average cycle left      &lt;- secondary line
 *                -----------------------
 *                Since refill    1h 45m
 *                Average cycle   4h 05m
 *                History         3/10 cycles
 *                Lifetime        7 refills
 *                [ HOLD TO FORCE REFILL ]
 *                [ PARFUM MODE          v]      &lt;- tap to expand inline
 *                    [ - ][   30   ][ + ]
 *                    MINUTES . 1-360
 *                    -----------o-----------
 *                    [ CONTINUOUS ][ 10 SEC ]
 *                    [    OFF    ][  START  ]
 *                [    FORCE SHUTDOWN    ]      &lt;- locks the diffuser off
 *                [        CLOSE      ]
 *
 *              The Parfum section is a true inline accordion, not a
 *              separate popup - tapping the header toggles a local
 *              expanded flag, fades the panel in/out, and swaps the
 *              header's corner radii so it reads as one continuous card
 *              whether collapsed or open. It opens pre-filled with live
 *              remaining minutes while a run is active, or the last
 *              minutes/mode actually sent via START otherwise - persisted
 *              in SharedPreferences (see
 *              _loadLastParfumSettings()/_saveLastParfumSettings()), so it
 *              survives an app restart, not just this session. Controls
 *              mirror ParfumPopup's (minutes stepper + slider + mode chips
 *              + OFF/START) but drive the exact same DataSend calls
 *              directly, so ParfumPopup itself is no longer reachable from
 *              anywhere in the app - see its own class doc.
 *
 *              FORCE SHUTDOWN (below the Parfum accordion) is the "shut the
 *              diffuser down for this session, no matter what" option: it
 *              immediately turns the diffuser off and locks it against any
 *              further mode-changing command - this app's own turn-on/parfum-
 *              start, and just as importantly SmartTV_R4's automatic auto-on/
 *              idle-pulse triggers - until a plain shutdown is received
 *              (SmartTV's own auto-off when everything goes idle, most
 *              commonly). There's deliberately no "unlock" button here: the
 *              lock is meant to be cleared by that natural cycle, not by
 *              re-tapping this. See DataSend.sendDiffuserForceShutdown() and
 *              ProtoLink.cpp's DIFFUSER_FORCE_SHUTDOWN case (Diffuser
 *              firmware) for the actual lock behavior.
 *
 *              Usage (see StatusManager.init()):
 *                new DiffuserUsagePopup(Main).show(anchor,
 *                    diffuserRefillPercent, accumMin, avgMin, refillCount,
 *                    totalRefills, parfumActive, parfumRemainingMin,
 *                    isOutOfWater, forceShutdownActive);
 *
 *              isOutOfWater short-circuits the whole REMAINING/LEARNING
 *              estimate with an OUT OF WATER headline instead - the
 *              firmware resets its usage accumulator the moment OOW is
 *              actually detected (see USAGE::finalizeRefillCycle() in the
 *              diffuser .ino), so accumMin reads ~0 right after a real OOW
 *              event, which the normal estimate math would otherwise
 *              misread as "just refilled, plenty of time left" - precisely
 *              backwards from reality.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class DiffuserUsagePopup {                                     // diffuser refill/Parfum long-press dialog

    private static final int CARD_WIDTH_DP = 250;                    // fixed card width, dp - matches ParfumPopup/TestModePopup
    private static final float DIM_AMOUNT = 0.45f;                   // backdrop dim amount behind the card
    private static final int REFILL_HOLD_MS = 5000;                  // hold duration required on FORCE REFILL before it fires
    private static final int REFILL_BUTTON_HEIGHT_DP = 36;           // fixed height, prevents the fill overlay from expanding the popup

    private static final int PARFUM_MIN_MINUTES = 1;                 // minimum allowed Parfum duration, minutes
    private static final int PARFUM_MAX_MINUTES = 360;               // maximum allowed Parfum duration, minutes - mirrors firmware PARFUM_MAX_MIN

    private static final int PARFUM_DEFAULT_MINUTES = 30;            // fallback minutes if no saved settings exist yet
    private static final int PARFUM_DEFAULT_MODE    = 0; // CONTINUOUS

    /**
     * Last minutes/mode actually sent via START - persisted to SharedPreferences
     * (not just in-memory) so it survives an app restart, not just this
     * session. Written by _saveLastParfumSettings(), read by
     * _loadLastParfumSettings() to pre-fill the accordion whenever Parfum
     * isn't currently running (see show()'s doc for the "remaining minutes
     * if ON, last-sent settings if OFF" rule).
     */
    private static final String PARFUM_PREFS_NAME = "FuZz_Parfum";   // SharedPreferences file name for saved Parfum settings
    private static final String PARFUM_PREF_MINUTES = "minutes";      // key for the last-sent minutes value
    private static final String PARFUM_PREF_MODE    = "mode";         // key for the last-sent mode index

    private final Context ctx;                                        // owning context, used for resources/theming/services
    private PopupWindow popup;                                        // the currently shown popup instance, if any

    private ValueAnimator refillHoldAnimator;                        // running hold-to-confirm fill animation, if any - cancelled on early release

    /**
     * Creates the popup helper bound to a context.
     *
     * @param ctx Android context used for resources, theming, and services.
     */
    public DiffuserUsagePopup(Context ctx) {                         // stores the owning context
        this.ctx = ctx;                                                // save context for later use in show()
    }

    /**
     * Builds and shows the remaining-time dialog dead-center on screen.
     *
     * @param anchor             Any attached view - used only as the window token.
     * @param percent            Current badge percent (0-100), or -1 while still
     *                           learning (no refill history yet).
     * @param accumMin           Effective minutes run since the last refill.
     * @param avgMin             Rolling average of completed refill cycles, minutes.
     * @param refillCount        Valid entries in the rolling history, 0-10.
     * @param totalRefills       Lifetime refill count.
     * @param parfumActive       True while Parfum mode is currently running.
     * @param parfumRemainingMin Live remaining minutes (shown, and used as the
     *                           accordion's initial value while active); ignored when 0.
     * @param isOutOfWater       True when the diffuser is currently reporting out-of-water
     *                           (same signal that drives its icon + vibrate alert elsewhere) -
     *                           overrides the whole REMAINING/LEARNING estimate below, since
     *                           accumMin reads ~0 right after a real OOW event and would
     *                           otherwise be misread as "just refilled".
     * @param forceShutdownActive True while the diffuser's force-shutdown lock is engaged -
     *                           shows the locked banner and disables the FORCE SHUTDOWN button.
     * @returns void — displays the popup as a side effect.
     */
    public void show(View anchor, int percent, int accumMin, int avgMin, int refillCount, int totalRefills,
                      boolean parfumActive, int parfumRemainingMin, boolean isOutOfWater,
                      boolean forceShutdownActive) { // builds and shows the refill/Parfum dialog
        // Guards against WindowManager.BadTokenException if the anchor's
        // activity finished (or the view detached) before this ran - see
        // ColorWheelPopup.show() for the full explanation.
        if (anchor.getWindowToken() == null) return;                   // anchor is detached, can't show safely
        if (ctx instanceof Activity) {                                  // context is an Activity, can check lifecycle state
            Activity act = (Activity) ctx;                              // cast for lifecycle checks
            if (act.isFinishing() || act.isDestroyed()) return;         // activity is going away, don't show
        }

        float dp = ctx.getResources().getDisplayMetrics().density;      // density for dp-to-px conversions
        int titleCol  = ThemeManager.getColor(ctx, R.color.skbar_settings_title); // theme-resolved title/text color
        int cardBgCol = ThemeManager.getColor(ctx, R.color.skbar_whole_settings); // theme-resolved card background color
        int strokeCol = ThemeManager.getColor(ctx, R.color.skbar_track_color); // theme-resolved default border/divider color
        int rowFill   = _blend(cardBgCol, 0xFFFFFFFF, 0.07f);           // slightly lifted row/box surface color

        boolean learning = (percent < 0 || refillCount == 0 || avgMin <= 0); // true while there isn't enough history for an estimate
        int accent = isOutOfWater
                ? ContextCompat_getColor(R.color.status_off_red)
                : learning
                ? ContextCompat_getColor(R.color.text_muted_grey)
                : (percent > 50) ? ContextCompat_getColor(R.color.status_on_green)
                : (percent > 20) ? ContextCompat_getColor(R.color.status_ready_yellow)
                : ContextCompat_getColor(R.color.status_off_red);        // accent color reflects OOW/learning/percent state

        LinearLayout card = new LinearLayout(ctx);                     // root vertical card container
        card.setOrientation(LinearLayout.VERTICAL);                    // stack header/body vertically

        // Accent header bar (top corners rounded to match the card)
        TextView header = new TextView(ctx);                           // "DIFFUSER REFILL" header text view
        header.setText("DIFFUSER REFILL");                               // fixed header title
        header.setAllCaps(true);                                        // force uppercase display
        header.setLetterSpacing(0.14f);                                 // wide letter spacing for header style
        header.setTypeface(null, Typeface.BOLD);                        // bold header text
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);             // header text size, sp
        header.setTextColor(titleCol);                                  // theme-resolved header text color
        header.setGravity(Gravity.CENTER);                              // center header text
        header.setPadding(0, (int) (12 * dp), 0, (int) (12 * dp));      // vertical padding around header text
        GradientDrawable headerBg = new GradientDrawable();             // rounded-top header background
        headerBg.setColor(ThemeManager.getColor(ctx, R.color.tab_active_tint)); // fill with theme wash accent
        float r = 16 * dp;                                              // corner radius in px
        headerBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});   // round only the top two corners
        header.setBackground(headerBg);                                 // apply header background
        card.addView(header);                                           // add header to card

        // Underline strip - tinted to match the badge's current state
        View bar = new View(ctx);                                      // thin divider bar under the header
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (2 * dp))); // full width, 2dp tall
        bar.setBackgroundColor(accent);                                  // divider tinted to the current status accent
        card.addView(bar);                                              // add divider to card

        // Body
        LinearLayout body = new LinearLayout(ctx);                     // vertical container for the popup body
        body.setOrientation(LinearLayout.VERTICAL);                    // stack body sections vertically
        body.setPadding((int) (14 * dp), (int) (14 * dp), (int) (14 * dp), (int) (14 * dp)); // body inner padding

        if (isOutOfWater) {                                              // out-of-water headline branch
            TextView big = new TextView(ctx);                           // "OUT OF WATER" big headline
            big.setText("OUT OF WATER");                                  // headline text
            big.setAllCaps(true);                                        // force uppercase display
            big.setLetterSpacing(0.04f);                                 // slight letter spacing for headline style
            big.setTypeface(null, Typeface.BOLD);                        // bold headline
            big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);            // large headline text size, sp
            big.setTextColor(accent);                                    // status-accent colored headline
            big.setGravity(Gravity.CENTER);                              // center headline text
            big.setPadding(0, 0, 0, (int) (6 * dp));                    // bottom padding before the subline
            body.addView(big);                                           // add headline to body

            TextView sub = new TextView(ctx);                           // explanatory subline
            sub.setText("Refill now - the numbers below reset the moment this was detected, "
                    + "so they reflect the new cycle, not how urgent this is.");
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);            // subline text size, sp
            sub.setTextColor(titleCol);                                  // theme-resolved subline color
            sub.setAlpha(0.75f);                                          // slightly muted subline
            sub.setGravity(Gravity.CENTER);                              // center subline text
            sub.setPadding(0, 0, 0, (int) (12 * dp));                   // bottom padding before the stats box
            body.addView(sub);                                           // add subline to body
        } else if (learning) {                                           // not enough history yet branch
            TextView big = new TextView(ctx);                           // "LEARNING" big headline
            big.setText("LEARNING");                                     // headline text
            big.setTypeface(null, Typeface.BOLD);                        // bold headline
            big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);            // large headline text size, sp
            big.setTextColor(accent);                                    // status-accent colored headline
            big.setGravity(Gravity.CENTER);                              // center headline text
            big.setPadding(0, 0, 0, (int) (6 * dp));                    // bottom padding before the subline
            body.addView(big);                                           // add headline to body

            TextView sub = new TextView(ctx);                           // explanatory subline
            sub.setText("No completed refill cycle yet - still building the history this estimate needs.");
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);            // subline text size, sp
            sub.setTextColor(titleCol);                                  // theme-resolved subline color
            sub.setAlpha(0.75f);                                          // slightly muted subline
            sub.setGravity(Gravity.CENTER);                              // center subline text
            sub.setPadding(0, 0, 0, (int) (12 * dp));                   // bottom padding before the stats box
            body.addView(sub);                                           // add subline to body
        } else {                                                          // normal estimate branch, enough history exists
            int remainingMin = Math.max(0, avgMin - accumMin);           // remaining minutes until estimated refill
            TextView big = new TextView(ctx);                           // remaining-time big headline
            big.setText(remainingMin > 0 ? (_fmtDuration(remainingMin) + " REMAINING") : "REFILL DUE NOW"); // formatted remaining time or overdue message
            big.setAllCaps(true);                                        // force uppercase display
            big.setLetterSpacing(0.04f);                                 // slight letter spacing for headline style
            big.setTypeface(null, Typeface.BOLD);                        // bold headline
            big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);            // large headline text size, sp
            big.setTextColor(accent);                                    // status-accent colored headline
            big.setGravity(Gravity.CENTER);                              // center headline text
            big.setPadding(0, 0, 0, (int) (4 * dp));                    // bottom padding before the subline
            body.addView(big);                                           // add headline to body

            TextView sub = new TextView(ctx);                           // "X% of average cycle left" subline
            sub.setText(percent + "% of average cycle left");            // percent-remaining subline text
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);            // subline text size, sp
            sub.setTextColor(titleCol);                                  // theme-resolved subline color
            sub.setAlpha(0.75f);                                          // slightly muted subline
            sub.setGravity(Gravity.CENTER);                              // center subline text
            sub.setPadding(0, 0, 0, (int) (12 * dp));                   // bottom padding before the stats box
            body.addView(sub);                                           // add subline to body
        }

        body.addView(_buildDivider(dp, strokeCol));                     // hairline divider before the stats box

        LinearLayout statsBox = new LinearLayout(ctx);                 // vertical container for the stat rows
        statsBox.setOrientation(LinearLayout.VERTICAL);                // stack stat rows vertically
        GradientDrawable statsBg = new GradientDrawable();              // stats box background
        statsBg.setColor(rowFill);                                      // lifted surface fill for the stats box
        statsBg.setCornerRadius(10 * dp);                                // rounded stats box corners
        statsBox.setBackground(statsBg);                                // apply stats box background
        statsBox.setPadding((int) (10 * dp), (int) (8 * dp), (int) (10 * dp), (int) (8 * dp)); // stats box inner padding
        int statsMarginTop = (int) (8 * dp);                            // gap above the stats box
        LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        statsLp.setMargins(0, statsMarginTop, 0, 0);                    // apply top margin
        statsBox.setLayoutParams(statsLp);                               // apply layout params

        // "Since refill" is the running-time number (how long it's actually been
        // working, as opposed to REMAINING above) - tinted with the same accent
        // as the header/REMAINING line instead of plain titleCol like the other
        // rows, so it still stands out at a glance without needing a duplicate
        // headline of its own outside this box.
        statsBox.addView(_statRow("Since refill", _fmtDuration(accumMin), accent, titleCol, dp)); // accent-tinted running-time row
        statsBox.addView(_statRow("Average cycle", avgMin > 0 ? _fmtDuration(avgMin) : "-", titleCol, dp)); // average cycle duration row
        statsBox.addView(_statRow("History", refillCount + "/10 cycles", titleCol, dp)); // rolling history depth row
        statsBox.addView(_statRow("Lifetime", totalRefills + " refill" + (totalRefills == 1 ? "" : "s"), titleCol, dp)); // lifetime refill count row
        body.addView(statsBox);                                         // add stats box to body

        // MARK AS REFILLED (hold 5s to confirm)
        // Manual refill: tells the diffuser to bank the current usage cycle
        // into its refill history right now and reset the accumulator, for
        // when the user tops it off proactively rather than waiting for an
        // actual out-of-water drop (the only other thing that finalizes a
        // cycle). See DataSend.sendDiffuserManualRefill() / diffuser "Dr".
        // Gated behind a 5-second press-and-hold (with a filling progress
        // overlay) rather than a plain tap, since it resets tracked usage
        // history and shouldn't be triggerable by an accidental touch.
        FrameLayout refillContainer = new FrameLayout(ctx);             // hold-to-refill button container
        refillContainer.setClickable(true);                             // make the container respond to touch
        refillContainer.setFocusable(true);                             // allow the container to receive focus
        GradientDrawable refillBg = new GradientDrawable();             // refill button background
        refillBg.setColor(ContextCompat_getColor(R.color.status_on_green)); // green "positive action" fill
        refillBg.setCornerRadius(10 * dp);                                // rounded button corners
        refillBg.setStroke((int) dp, _blend(ContextCompat_getColor(R.color.status_on_green), 0xFFFFFFFF, 0.38f)); // lighter-green border
        refillContainer.setBackground(refillBg);                         // apply refill button background
        refillContainer.setClipToOutline(true);   // clips the square fill overlay below to these rounded corners
        refillContainer.setElevation(2 * dp);                             // slight lift above the surrounding body
        LinearLayout.LayoutParams refillLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (REFILL_BUTTON_HEIGHT_DP * dp)); // full width, fixed height
        refillLp.setMargins(0, (int) (14 * dp), 0, 0);                  // gap above the button
        refillContainer.setLayoutParams(refillLp);                       // apply layout params

        // Fill overlay - brighter tint, grows left-to-right as the hold progresses.
        // Left-anchored scaleX instead of width/level animation: simplest way to get
        // a clean, jank-free fill with a plain View, and setClipToOutline() above
        // takes care of matching the container's rounded corners without needing
        // this view to carry its own matching corner radius.
        View refillFill = new View(ctx);                                // the growing fill overlay view
        refillFill.setBackgroundColor(_blend(ContextCompat_getColor(R.color.status_on_green), 0xFFFFFFFF, 0.35f)); // brighter tint than the base button
        refillFill.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)); // fills the whole button container
        refillFill.setPivotX(0f);                                        // scale grows from the left edge
        refillFill.setScaleX(0f);                                        // starts fully collapsed (no progress)
        refillContainer.addView(refillFill);                             // add fill overlay beneath the label

        TextView refillBtn = new TextView(ctx);                         // "HOLD TO FORCE REFILL" button label
        refillBtn.setText("HOLD TO FORCE REFILL");                        // initial button label text
        refillBtn.setAllCaps(true);                                       // force uppercase display
        refillBtn.setLetterSpacing(0.06f);                                // slight letter spacing for button label style
        refillBtn.setTypeface(null, Typeface.BOLD);                       // bold button label
        refillBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);           // button label text size, sp
        refillBtn.setTextColor(0xFFFFFFFF);                               // white button label text
        refillBtn.setGravity(Gravity.CENTER);                             // center button label text
        refillBtn.setIncludeFontPadding(false);                           // avoid extra vertical font padding
        refillBtn.setPadding((int) (12 * dp), 0, (int) (12 * dp), 0);    // horizontal padding around label text
        refillBtn.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)); // fills the whole button container
        refillContainer.addView(refillBtn);                              // add label on top of the fill overlay

        refillContainer.setOnTouchListener((v, event) -> {               // drives the hold-to-confirm gesture
            switch (event.getActionMasked()) {                          // dispatch on touch action type
                case MotionEvent.ACTION_DOWN:                            // finger just went down on the button
                    _startRefillHold(refillFill, refillBtn);              // begin the 5s hold animation
                    return true;                                          // consume the event
                case MotionEvent.ACTION_UP:                               // finger lifted
                case MotionEvent.ACTION_CANCEL:                           // gesture cancelled
                    _cancelRefillHold(refillFill, refillBtn);              // abort the hold if it hadn't completed
                    return true;                                          // consume the event
                default:
                    return false;                                         // let other actions fall through unconsumed
            }
        });
        body.addView(refillContainer);                                   // add refill button to body

        // PARFUM MODE (true inline accordion)
        // Moved here from the diffuser status icon's own long-press (see
        // StatusManager.init()'s note) so every diffuser action lives
        // behind one obvious entry point instead of two different
        // long-press targets. Tapping the header expands/collapses the
        // panel below it in place - see the class doc for the full layout.
        int parfumViolet = ContextCompat_getColor(R.color.status_parfum_violet); // Parfum section's accent color
        int parfumFill   = _blend(parfumViolet, cardBgCol, 0.82f);       // muted violet-tinted panel header fill

        // Remaining minutes from the board while a run is active (live,
        // authoritative); otherwise fall back to whatever was last actually
        // sent via START, persisted across app restarts - see
        // _loadLastParfumSettings(). The board never relays which mode is
        // currently running, so the last-sent mode is the best guess either way.
        int[] lastSettings = _loadLastParfumSettings();                 // previously-saved minutes/mode
        final int[]     minutesHolder  = { (parfumActive && parfumRemainingMin > 0)
                ? Math.min(parfumRemainingMin, PARFUM_MAX_MINUTES) : lastSettings[0] }; // seed with live remaining time or last-sent value
        final int[]     modeHolder     = { lastSettings[1] };            // seed with last-sent mode index
        // Always opens collapsed, even mid-run - see parfumHeaderActive
        // below for the always-visible "ACTIVE" indicator that keeps a
        // running session from going invisible while collapsed.
        final boolean[] expandedHolder = { false };                      // accordion starts collapsed

        LinearLayout parfumGroup = new LinearLayout(ctx);               // container for the header + panel
        parfumGroup.setOrientation(LinearLayout.VERTICAL);              // stack header above panel
        LinearLayout.LayoutParams parfumGroupLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        parfumGroupLp.setMargins(0, (int) (8 * dp), 0, 0);              // gap above the Parfum group
        parfumGroup.setLayoutParams(parfumGroupLp);                      // apply layout params

        // Header - the only always-visible part; toggles the panel below it.
        LinearLayout parfumHeader = new LinearLayout(ctx);              // tappable header row toggling the accordion
        parfumHeader.setOrientation(LinearLayout.HORIZONTAL);           // lay label/active-indicator/chevron side by side
        parfumHeader.setGravity(Gravity.CENTER);                        // center header row content
        parfumHeader.setClickable(true);                                 // make header tappable
        parfumHeader.setFocusable(true);                                 // allow header to receive focus
        parfumHeader.setPadding(0, (int) (10 * dp), 0, (int) (10 * dp)); // header vertical padding

        TextView parfumLabel = new TextView(ctx);                       // "PARFUM MODE" label
        parfumLabel.setText("PARFUM MODE");                               // fixed header label text
        parfumLabel.setAllCaps(true);                                     // force uppercase display
        parfumLabel.setLetterSpacing(0.06f);                              // slight letter spacing for label style
        parfumLabel.setTypeface(null, Typeface.BOLD);                    // bold header label
        parfumLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);        // header label text size, sp
        parfumLabel.setTextColor(parfumViolet);                          // Parfum-accent colored label
        parfumHeader.addView(parfumLabel);                                // add label to header

        // Small always-visible "running" indicator - the panel itself now
        // always starts collapsed (see expandedHolder above), so without
        // this a Parfum session already in progress would look identical
        // to one that's off until the user thinks to tap the header.
        if (parfumActive) {                                               // a Parfum run is currently in progress
            TextView parfumHeaderActive = new TextView(ctx);             // "• Xm LEFT" running indicator
            parfumHeaderActive.setText("  •  " + Math.max(parfumRemainingMin, 1) + "m LEFT"); // remaining-minutes indicator text
            parfumHeaderActive.setTypeface(null, Typeface.BOLD);          // bold indicator text
            parfumHeaderActive.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10); // indicator text size, sp
            parfumHeaderActive.setTextColor(parfumViolet);                 // Parfum-accent colored indicator
            parfumHeaderActive.setAlpha(0.85f);                            // slightly muted indicator
            parfumHeader.addView(parfumHeaderActive);                      // add indicator to header
        }

        TextView parfumChevron = new TextView(ctx);                     // expand/collapse chevron glyph
        parfumChevron.setText("▾"); // ▾ - rotated 180° when expanded (see toggle handler)
        parfumChevron.setTextColor(parfumViolet);                        // Parfum-accent colored chevron
        parfumChevron.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);      // chevron text size, sp
        LinearLayout.LayoutParams chevronLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT); // wrap content size
        chevronLp.setMargins((int) (5 * dp), 0, 0, 0);                  // gap before the chevron
        parfumChevron.setLayoutParams(chevronLp);                        // apply layout params
        parfumChevron.setRotation(expandedHolder[0] ? 180f : 0f);       // initial rotation matches starting collapsed state
        parfumHeader.addView(parfumChevron);                             // add chevron to header

        parfumGroup.addView(parfumHeader);                               // add header to the Parfum group

        // Panel - minutes stepper + slider + mode chips + OFF/START, same
        // controls ParfumPopup had, driving the exact same DataSend calls.
        LinearLayout parfumPanel = new LinearLayout(ctx);               // expandable panel with all Parfum controls
        parfumPanel.setOrientation(LinearLayout.VERTICAL);              // stack panel controls vertically
        parfumPanel.setPadding((int) (10 * dp), (int) (10 * dp), (int) (10 * dp), (int) (10 * dp)); // panel inner padding
        parfumPanel.setVisibility(expandedHolder[0] ? View.VISIBLE : View.GONE); // initially hidden, since accordion starts collapsed
        GradientDrawable parfumPanelBg = new GradientDrawable();        // panel background
        parfumPanelBg.setColor(_blend(parfumFill, 0xFF000000, 0.12f));  // slightly darkened violet-tinted fill
        parfumPanelBg.setCornerRadii(new float[]{0, 0, 0, 0, 10 * dp, 10 * dp, 10 * dp, 10 * dp}); // round only the bottom corners, seams into header
        parfumPanelBg.setStroke((int) dp, parfumViolet);                 // Parfum-accent colored border
        parfumPanel.setBackground(parfumPanelBg);                        // apply panel background
        parfumGroup.addView(parfumPanel);                                 // add panel to the Parfum group

        if (parfumActive) {                                               // a Parfum run is currently in progress
            TextView activeState = new TextView(ctx);                    // "ACTIVE — X MIN LEFT" panel banner
            activeState.setText("ACTIVE — " + Math.max(parfumRemainingMin, 1) + " MIN LEFT"); // active-state banner text
            activeState.setAllCaps(true);                                 // force uppercase display
            activeState.setLetterSpacing(0.06f);                          // slight letter spacing for banner style
            activeState.setTypeface(null, Typeface.BOLD);                 // bold banner text
            activeState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);     // banner text size, sp
            activeState.setTextColor(parfumViolet);                       // Parfum-accent colored banner
            activeState.setGravity(Gravity.CENTER);                       // center banner text
            activeState.setPadding(0, 0, 0, (int) (8 * dp));             // bottom padding before the stepper row
            parfumPanel.addView(activeState);                             // add banner to panel
        }

        // Minus / minutes value / plus row - centred as a compact trio
        // rather than stretched across the full row width.
        LinearLayout parfumStepRow = new LinearLayout(ctx);             // horizontal minus/value/plus row
        parfumStepRow.setOrientation(LinearLayout.HORIZONTAL);          // lay stepper elements side by side
        parfumStepRow.setGravity(Gravity.CENTER);                        // center the stepper trio

        final TextView minutesValue = new TextView(ctx);                // current minutes value display
        minutesValue.setText(String.valueOf(minutesHolder[0]));          // initial minutes value text
        minutesValue.setTypeface(null, Typeface.BOLD);                   // bold value text
        minutesValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);       // value text size, sp
        minutesValue.setTextColor(ThemeManager.getColor(ctx, R.color.text_default)); // theme-resolved value text color
        minutesValue.setGravity(Gravity.CENTER);                         // center value text
        minutesValue.setPadding(0, (int) (4 * dp), 0, (int) (4 * dp));  // vertical padding around value text
        GradientDrawable minutesBg = new GradientDrawable();             // minutes value chip background
        minutesBg.setColor(rowFill);                                     // lifted surface fill
        minutesBg.setCornerRadius(7 * dp);                                // rounded value chip corners
        minutesValue.setBackground(minutesBg);                           // apply value chip background

        final SeekBar parfumSlider = new SeekBar(ctx);                   // minutes slider, built here so step buttons can reference it

        TextView parfumMinus = _buildStepButton("−", rowFill, strokeCol, titleCol, dp,
                () -> _setParfumMinutes(minutesHolder[0] - 1, minutesHolder, minutesValue, parfumSlider)); // decrement stepper button
        TextView parfumPlus  = _buildStepButton("+", rowFill, strokeCol, titleCol, dp,
                () -> _setParfumMinutes(minutesHolder[0] + 1, minutesHolder, minutesValue, parfumSlider)); // increment stepper button

        LinearLayout.LayoutParams minutesValueLp = new LinearLayout.LayoutParams(
                (int) (38 * dp), LinearLayout.LayoutParams.WRAP_CONTENT); // fixed narrow width for the value chip
        minutesValueLp.setMargins((int) (6 * dp), 0, (int) (6 * dp), 0); // horizontal gaps around the value chip
        minutesValue.setLayoutParams(minutesValueLp);                     // apply layout params

        parfumStepRow.addView(parfumMinus);                               // add minus button to the trio
        parfumStepRow.addView(minutesValue);                              // add value chip to the trio
        parfumStepRow.addView(parfumPlus);                                // add plus button to the trio
        parfumPanel.addView(parfumStepRow);                               // add stepper trio to panel

        TextView minutesCaption = new TextView(ctx);                     // "MINUTES · 1-360" caption
        minutesCaption.setText("MINUTES · " + PARFUM_MIN_MINUTES + "-" + PARFUM_MAX_MINUTES); // caption showing valid range
        minutesCaption.setAllCaps(true);                                  // force uppercase display
        minutesCaption.setLetterSpacing(0.08f);                           // wide letter spacing for caption style
        minutesCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);       // small caption text size, sp
        minutesCaption.setTextColor(titleCol);                            // theme-resolved caption color
        minutesCaption.setAlpha(0.65f);                                    // muted caption
        minutesCaption.setGravity(Gravity.CENTER);                        // center caption text
        minutesCaption.setPadding(0, (int) (5 * dp), 0, (int) (3 * dp)); // vertical padding around caption
        parfumPanel.addView(minutesCaption);                              // add caption to panel

        parfumSlider.setMax(PARFUM_MAX_MINUTES - PARFUM_MIN_MINUTES);   // slider range matches the valid minutes span
        parfumSlider.setProgress(minutesHolder[0] - PARFUM_MIN_MINUTES); // initial slider position matches current minutes
        parfumSlider.getProgressDrawable().setTint(parfumViolet);        // tint the filled track to the Parfum accent
        parfumSlider.getThumb().setTint(parfumViolet);                   // tint the thumb to the Parfum accent
        LinearLayout.LayoutParams parfumSliderLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        parfumSliderLp.setMargins(0, (int) (2 * dp), 0, (int) (10 * dp)); // vertical spacing around the slider
        parfumSlider.setLayoutParams(parfumSliderLp);                     // apply layout params
        parfumPanel.addView(parfumSlider);                                // add slider to panel

        final boolean[] selfEditHolder = { false };                      // guards against feedback loops when syncing slider/value programmatically
        parfumSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() { // listens for user drag on the slider
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) { // fired on any progress change
                if (!fromUser || selfEditHolder[0]) return;               // ignore programmatic updates, only react to user drags
                minutesHolder[0] = progress + PARFUM_MIN_MINUTES;         // update minutes from slider position
                minutesValue.setText(String.valueOf(minutesHolder[0]));  // sync the value display
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }   // no-op: nothing needed on drag start
            @Override public void onStopTrackingTouch(SeekBar sb) { }    // no-op: nothing needed on drag end
        });

        // Dispense mode chips - CONTINUOUS / 10 SEC (DataSend.PARFUM_MODES)
        LinearLayout modeRow = new LinearLayout(ctx);                    // horizontal row of mode chips
        modeRow.setOrientation(LinearLayout.HORIZONTAL);                 // lay chips side by side
        LinearLayout.LayoutParams modeRowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        modeRowLp.setMargins(0, 0, 0, (int) (8 * dp));                   // bottom margin before the OFF/START row
        modeRow.setLayoutParams(modeRowLp);                               // apply layout params

        TextView[] modeBtns = new TextView[DataSend.PARFUM_MODES.length]; // one chip per defined Parfum mode
        for (int m = 0; m < DataSend.PARFUM_MODES.length; m++) {          // walk every mode
            final int idx = m;                                            // effectively-final index for the click lambda
            TextView chip = new TextView(ctx);                            // this mode's chip text view
            chip.setText(DataSend.PARFUM_MODES[m]);                       // set the mode's display name
            chip.setAllCaps(true);                                        // force uppercase display
            chip.setLetterSpacing(0.04f);                                 // slight letter spacing for chip style
            chip.setTypeface(null, Typeface.BOLD);                        // bold chip label
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);             // chip text size, sp
            chip.setGravity(Gravity.CENTER);                              // center chip text
            chip.setPadding(0, (int) (7 * dp), 0, (int) (7 * dp));       // vertical padding around chip text
            chip.setClickable(true);                                      // make chip tappable
            chip.setFocusable(true);                                      // allow chip to receive focus
            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);          // zero base width, equal share of the row
            if (m > 0) chipLp.setMargins((int) (6 * dp), 0, 0, 0);       // gap between chips, except before the first
            chip.setLayoutParams(chipLp);                                  // apply layout params
            modeBtns[m] = chip;                                            // remember this chip for later repainting
            chip.setOnClickListener(v -> {                                 // tapping a chip selects that mode
                modeHolder[0] = idx;                                       // update selected mode index
                _refreshParfumModeChips(modeBtns, modeHolder[0], parfumViolet, rowFill, strokeCol, titleCol, dp); // repaint chip selection states
            });
            modeRow.addView(chip);                                         // add chip to the mode row
        }
        _refreshParfumModeChips(modeBtns, modeHolder[0], parfumViolet, rowFill, strokeCol, titleCol, dp); // initial paint of chip selection
        parfumPanel.addView(modeRow);                                     // add mode row to panel

        // OFF / START row
        LinearLayout parfumActionRow = new LinearLayout(ctx);           // horizontal OFF/START action row
        parfumActionRow.setOrientation(LinearLayout.HORIZONTAL);        // lay OFF and START side by side

        TextView parfumOff = new TextView(ctx);                         // "OFF" action button
        parfumOff.setText("OFF");                                         // OFF button label
        parfumOff.setAllCaps(true);                                       // force uppercase display
        parfumOff.setLetterSpacing(0.06f);                                // slight letter spacing for button style
        parfumOff.setTypeface(null, Typeface.BOLD);                       // bold button label
        parfumOff.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);           // button text size, sp
        parfumOff.setGravity(Gravity.CENTER);                             // center button text
        parfumOff.setPadding(0, (int) (8 * dp), 0, (int) (8 * dp));      // vertical padding around button text
        parfumOff.setClickable(true);                                     // make button tappable
        parfumOff.setFocusable(true);                                     // allow button to receive focus
        parfumOff.setEnabled(parfumActive);                               // only enabled while a run is active
        parfumOff.setAlpha(parfumActive ? 1f : 0.4f);                    // dim when disabled
        GradientDrawable offBg = new GradientDrawable();                 // OFF button background
        offBg.setColor(android.graphics.Color.TRANSPARENT);               // transparent fill, outlined style
        offBg.setCornerRadius(8 * dp);                                    // rounded button corners
        offBg.setStroke((int) dp, ContextCompat_getColor(R.color.status_off_red)); // red outline
        parfumOff.setBackground(offBg);                                   // apply OFF button background
        parfumOff.setTextColor(ContextCompat_getColor(R.color.status_off_red)); // red button text
        LinearLayout.LayoutParams offLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);              // zero base width, equal share of the row
        offLp.setMargins(0, 0, (int) (6 * dp), 0);                       // gap before the START button
        parfumOff.setLayoutParams(offLp);                                  // apply layout params
        parfumOff.setOnClickListener(v -> {                                // tapping OFF cancels the running Parfum session
            if (ctx instanceof MainActivity) {                             // only act if hosted in MainActivity
                MainActivity main = (MainActivity) ctx;                    // cast to access app state
                main.DATAs.sendParfumOff();                                 // send the Parfum-off command
                main._Toast("{ PARFUM OFF }");                             // confirm via toast
                main._Console(false, "►►", "PARFUM {#R}OFF{##}");         // log to the app console
            }
            if (popup != null) popup.dismiss();                           // close the popup after acting
        });
        parfumActionRow.addView(parfumOff);                                // add OFF button to the action row

        TextView parfumStart = new TextView(ctx);                        // "START" action button
        parfumStart.setText("START");                                      // START button label
        parfumStart.setAllCaps(true);                                      // force uppercase display
        parfumStart.setLetterSpacing(0.06f);                               // slight letter spacing for button style
        parfumStart.setTypeface(null, Typeface.BOLD);                      // bold button label
        parfumStart.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);          // button text size, sp
        parfumStart.setTextColor(ThemeManager.getColor(ctx, R.color.wheel_label_text)); // ink that reads on the violet fill
        parfumStart.setGravity(Gravity.CENTER);                            // center button text
        parfumStart.setPadding(0, (int) (8 * dp), 0, (int) (8 * dp));     // vertical padding around button text
        parfumStart.setClickable(true);                                    // make button tappable
        parfumStart.setFocusable(true);                                    // allow button to receive focus
        GradientDrawable startBg = new GradientDrawable();                 // START button background
        startBg.setColor(parfumViolet);                                     // solid Parfum-accent fill
        startBg.setCornerRadius(8 * dp);                                    // rounded button corners
        parfumStart.setBackground(startBg);                                 // apply START button background
        LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);               // zero base width, equal share of the row
        parfumStart.setLayoutParams(startLp);                               // apply layout params
        parfumStart.setOnClickListener(v -> {                              // tapping START begins a new Parfum session
            if (ctx instanceof MainActivity) {                             // only act if hosted in MainActivity
                MainActivity main = (MainActivity) ctx;                    // cast to access app state
                _saveLastParfumSettings(minutesHolder[0], modeHolder[0]);  // persist these settings for next time
                main.DATAs.sendParfum(minutesHolder[0], modeHolder[0]);    // send the Parfum-start command
                String modeLbl = DataSend.PARFUM_MODES[modeHolder[0]];     // resolve the selected mode's display name
                main._Toast("{ PARFUM " + minutesHolder[0] + " MIN · " + modeLbl + " }"); // confirm via toast
                main._Console(false, "►►", "PARFUM {#G}ON{##} [{#C}" + minutesHolder[0]
                        + " MIN{##}] {#C}" + modeLbl + "{##}");             // log to the app console
            }
            if (popup != null) popup.dismiss();                           // close the popup after acting
        });
        parfumActionRow.addView(parfumStart);                              // add START button to the action row
        parfumPanel.addView(parfumActionRow);                              // add action row to panel

        // Toggle: fade the panel in/out, flip the chevron, swap the
        // header's corner radii so it reads as one seamless card either way.
        parfumHeader.setOnClickListener(v -> {                             // tapping the header toggles the accordion
            boolean nowExpanded = !expandedHolder[0];                      // flip expanded state
            expandedHolder[0] = nowExpanded;                                // store new expanded state
            parfumChevron.animate().rotation(nowExpanded ? 180f : 0f).setDuration(150).start(); // rotate chevron to match

            GradientDrawable headerBg2 = new GradientDrawable();           // repainted header background for the new state
            headerBg2.setColor(parfumFill);                                 // header fill color
            float rr = 10 * dp;                                             // corner radius in px
            headerBg2.setCornerRadii(nowExpanded
                    ? new float[]{rr, rr, rr, rr, 0, 0, 0, 0}
                    : new float[]{rr, rr, rr, rr, rr, rr, rr, rr});        // square bottom corners when expanded, seams into the panel
            headerBg2.setStroke((int) dp, parfumViolet);                    // Parfum-accent colored border
            parfumHeader.setBackground(headerBg2);                          // apply repainted header background

            if (nowExpanded) {                                              // opening the panel
                parfumPanel.setAlpha(0f);                                   // start transparent for a fade-in
                parfumPanel.setVisibility(View.VISIBLE);                    // make panel visible before animating
                parfumPanel.animate().alpha(1f).setDuration(150).start();   // fade panel in
            } else {                                                        // closing the panel
                parfumPanel.animate().alpha(0f).setDuration(120)            // fade panel out
                        .withEndAction(() -> parfumPanel.setVisibility(View.GONE)) // then collapse layout space
                        .start();                                            // begin the fade-out
            }
        });
        // Seed the header's initial background (same corner-radius logic as the toggle above).
        GradientDrawable initialHeaderBg = new GradientDrawable();         // header background matching the starting state
        initialHeaderBg.setColor(parfumFill);                               // header fill color
        float initialR = 10 * dp;                                           // corner radius in px
        initialHeaderBg.setCornerRadii(expandedHolder[0]
                ? new float[]{initialR, initialR, initialR, initialR, 0, 0, 0, 0}
                : new float[]{initialR, initialR, initialR, initialR, initialR, initialR, initialR, initialR}); // matches whether it starts expanded
        initialHeaderBg.setStroke((int) dp, parfumViolet);                  // Parfum-accent colored border
        parfumHeader.setBackground(initialHeaderBg);                        // apply initial header background

        body.addView(parfumGroup);                                          // add the whole Parfum group to body

        // FORCE SHUTDOWN - see the class doc for the full behavior. Plain
        // tap (not hold-confirm like refill above): shutting the diffuser
        // down is not a destructive/data-losing action, so it doesn't need
        // the same accidental-touch guard.
        if (forceShutdownActive) {                                          // lock is currently engaged
            TextView lockBanner = new TextView(ctx);                       // "LOCKED" banner, same language as Parfum's ACTIVE banner
            lockBanner.setText("🔒  FORCED OFF THIS SESSION");    // lock glyph + status text
            lockBanner.setAllCaps(true);                                    // force uppercase display
            lockBanner.setLetterSpacing(0.06f);                             // slight letter spacing for banner style
            lockBanner.setTypeface(null, Typeface.BOLD);                    // bold banner text
            lockBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);        // banner text size, sp
            lockBanner.setTextColor(ContextCompat_getColor(R.color.status_off_red)); // red status-accent colored banner
            lockBanner.setGravity(Gravity.CENTER);                          // center banner text
            lockBanner.setPadding(0, (int) (12 * dp), 0, 0);              // top gap above the banner
            body.addView(lockBanner);                                       // add banner to body
        }

        TextView forceShutdownBtn = new TextView(ctx);                     // "FORCE SHUTDOWN" button
        forceShutdownBtn.setText(forceShutdownActive ? "LOCKED" : "FORCE SHUTDOWN"); // label reflects current lock state
        forceShutdownBtn.setAllCaps(true);                                   // force uppercase display
        forceShutdownBtn.setLetterSpacing(0.06f);                            // slight letter spacing for button style
        forceShutdownBtn.setTypeface(null, Typeface.BOLD);                   // bold button label
        forceShutdownBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);       // button text size, sp
        forceShutdownBtn.setGravity(Gravity.CENTER);                         // center button text
        forceShutdownBtn.setPadding(0, (int) (8 * dp), 0, (int) (8 * dp)); // vertical padding around button text
        forceShutdownBtn.setClickable(!forceShutdownActive);                // already locked - nothing more this button can do
        forceShutdownBtn.setFocusable(!forceShutdownActive);                // matches clickable state
        forceShutdownBtn.setEnabled(!forceShutdownActive);                  // matches clickable state
        forceShutdownBtn.setAlpha(forceShutdownActive ? 0.4f : 1f);        // dim when disabled, same convention as parfumOff above
        GradientDrawable forceShutdownBg = new GradientDrawable();          // button background
        forceShutdownBg.setColor(android.graphics.Color.TRANSPARENT);       // transparent fill, outlined style - matches parfumOff
        forceShutdownBg.setCornerRadius(10 * dp);                            // rounded button corners
        forceShutdownBg.setStroke((int) dp, ContextCompat_getColor(R.color.status_off_red)); // red outline
        forceShutdownBtn.setBackground(forceShutdownBg);                    // apply button background
        forceShutdownBtn.setTextColor(ContextCompat_getColor(R.color.status_off_red)); // red button text
        LinearLayout.LayoutParams forceShutdownLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        forceShutdownLp.setMargins(0, (int) (10 * dp), 0, 0);              // gap above the button
        forceShutdownBtn.setLayoutParams(forceShutdownLp);                   // apply layout params
        forceShutdownBtn.setOnClickListener(v -> {                          // tapping the button engages the lock
            if (ctx instanceof MainActivity) {                               // only act if hosted in MainActivity
                MainActivity main = (MainActivity) ctx;                      // cast to access app state
                main.DATAs.sendDiffuserForceShutdown();                       // send the force-shutdown command
                main._Toast("{ DIFFUSER FORCED OFF }");                      // confirm via toast
                main._Console(false, "►►", "DIFFUSER FORCE SHUTDOWN {#R}ON{##}"); // log to the app console
            }
            if (popup != null) popup.dismiss();                             // close the popup after acting
        });
        body.addView(forceShutdownBtn);                                     // add button to body

        // CLOSE
        TextView closeBtn = new TextView(ctx);                             // "CLOSE" footer button
        closeBtn.setText("CLOSE");                                           // close button label
        closeBtn.setAllCaps(true);                                           // force uppercase display
        closeBtn.setLetterSpacing(0.06f);                                    // slight letter spacing for button style
        closeBtn.setTypeface(null, Typeface.BOLD);                           // bold close button label
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);               // close button text size, sp
        closeBtn.setTextColor(titleCol);                                     // theme-resolved close button text color
        closeBtn.setGravity(Gravity.CENTER);                                 // center close button text
        closeBtn.setPadding((int) (12 * dp), (int) (6 * dp), (int) (12 * dp), (int) (6 * dp)); // close button padding
        closeBtn.setClickable(true);                                         // make close button tappable
        closeBtn.setFocusable(true);                                         // allow close button to receive focus
        GradientDrawable closeBg = new GradientDrawable();                   // close button background
        closeBg.setColor(rowFill);                                            // lifted surface fill
        closeBg.setCornerRadius(10 * dp);                                     // rounded close button corners
        closeBg.setStroke((int) (1 * dp), strokeCol);                        // subtle themed border
        closeBtn.setBackground(closeBg);                                      // apply close button background
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        closeLp.setMargins(0, (int) (10 * dp), 0, 0);                        // gap above the close button
        closeBtn.setLayoutParams(closeLp);                                     // apply layout params
        closeBtn.setOnClickListener(v -> { if (popup != null) popup.dismiss(); }); // tapping CLOSE dismisses the popup
        body.addView(closeBtn);                                                // add close button to body

        card.addView(body);                                                    // add the completed body to the card

        // Card frame
        GradientDrawable cardBg = new GradientDrawable();                    // rounded card background
        cardBg.setColor(cardBgCol);                                          // fill with theme-resolved card color
        cardBg.setCornerRadius(16 * dp);                                      // uniform rounded corners
        cardBg.setStroke((int) (1 * dp), ThemeManager.getColor(ctx, R.color.stroke_line_color)); // thin themed border
        card.setBackground(cardBg);                                          // apply card background
        card.setClipToOutline(true);                                          // clip content to the rounded outline

        int widthPx = (int) (CARD_WIDTH_DP * dp);                             // fixed card width in px
        popup = new PopupWindow(card, widthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true); // build focusable popup around the card
        popup.setOutsideTouchable(true);                                       // tapping outside dismisses the popup
        popup.setFocusable(true);                                              // popup can receive focus/back-press
        popup.setBackgroundDrawable(new ColorDrawable(0));                     // transparent popup background (card supplies its own)
        popup.setElevation(16 * dp);                                           // shadow elevation for the popup
        try {
            popup.showAtLocation(anchor, Gravity.CENTER, 0, 0);               // show dead-center over the anchor's window
        } catch (WindowManager.BadTokenException e) {
            return; // activity finished in the gap between the checks above and here
        }

        _dimBehind(popup);                                                     // dim the window behind the popup
        _animateIn(card);                                                      // play scale/fade entrance animation
    }

    // ========================================================
    //  Helpers
    // ========================================================

    /**
     * Thin ContextCompat.getColor wrapper to keep the accent-color block
     * above readable.
     *
     * @param colorRes Color resource id to resolve.
     * @returns The resolved color.
     */
    private int ContextCompat_getColor(int colorRes) {                  // thin color resolution wrapper
        return androidx.core.content.ContextCompat.getColor(ctx, colorRes); // resolves the resource via ContextCompat
    }

    /**
     * Begins the 5-second hold-to-confirm fill on MARK AS REFILLED. Any
     * previous run is cancelled first (defensive - shouldn't normally
     * overlap since ACTION_DOWN only fires once per press).
     *
     * @param fill The overlay view whose scaleX tracks hold progress (0-1).
     * @param btn  The button label - swapped to a countdown-style prompt
     *             while held, so the fill isn't the only feedback.
     * @returns void — starts the hold animation as a side effect.
     */
    private void _startRefillHold(View fill, TextView btn) {           // begins 5s hold-to-confirm fill animation
        if (refillHoldAnimator != null) refillHoldAnimator.cancel();    // cancel any stray previous run defensively

        fill.animate().cancel();                                         // cancel any in-flight reset animation on the fill
        fill.setScaleX(0f);                                              // reset fill to empty before starting
        btn.setText("KEEP HOLDING...");                                  // swap label to the holding prompt

        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);              // drives fill progress from 0 to 1
        anim.setDuration(REFILL_HOLD_MS);                                 // over the full required hold duration
        anim.setInterpolator(new LinearInterpolator());                  // constant-rate fill, no easing
        anim.addUpdateListener(a -> fill.setScaleX((float) a.getAnimatedValue())); // update fill's scaleX each frame
        anim.addListener(new AnimatorListenerAdapter() {                 // tracks whether the hold completed or was cancelled
            private boolean cancelled = false;                           // true if the hold was released early

            @Override
            public void onAnimationCancel(Animator animation) {          // fired when the animator is cancelled
                cancelled = true;                                          // remember this was a cancellation
            }

            @Override
            public void onAnimationEnd(Animator animation) {             // fired when the animation finishes or is cancelled
                if (cancelled) return;                    // Released early - _cancelRefillHold() already handled it
                refillHoldAnimator = null;                                 // clear the tracked animator reference
                if (ctx instanceof MainActivity) {                         // only act if hosted in MainActivity
                    MainActivity main = (MainActivity) ctx;                // cast to access app state
                    main.DATAs.sendDiffuserManualRefill();                  // notify the diffuser of the manual refill
                    main._Toast("Diffuser marked as refilled");            // confirm via toast
                }
                if (popup != null) popup.dismiss();                        // close the popup after the completed hold
            }
        });
        refillHoldAnimator = anim;                                        // track this animator for cancellation
        anim.start();                                                     // begin the hold animation
    }

    /**
     * Releases before the 5s hold completes - aborts the pending refill and
     * snaps the fill overlay back to empty.
     *
     * @param fill The overlay view to reset.
     * @param btn  The button label to restore.
     * @returns void — cancels the hold and resets UI as a side effect.
     */
    private void _cancelRefillHold(View fill, TextView btn) {          // aborts hold, resets fill overlay
        if (refillHoldAnimator != null) {                                // a hold animation is currently running
            refillHoldAnimator.cancel();                                  // stop it before it can complete
            refillHoldAnimator = null;                                    // clear the tracked reference
        }
        btn.setText("HOLD TO FORCE REFILL");                              // restore the original button label
        fill.animate().scaleX(0f).setDuration(150).start();              // animate the fill back to empty
    }

    /**
     * Builds a small square +/- stepper button for the Parfum minutes row -
     * compact inline-accordion sizing (28dp, shrunk down from an earlier
     * 32dp so the whole minus/value/plus trio takes up less room).
     *
     * @param label     "-" or "+".
     * @param rowFill   Lifted surface fill colour.
     * @param strokeCol Border colour.
     * @param titleCol  Glyph colour.
     * @param dp        Display density factor.
     * @param onTap     Fired on every tap.
     * @returns The built, clickable stepper button.
     */
    private TextView _buildStepButton(String label, int rowFill, int strokeCol,
                                       int titleCol, float dp, Runnable onTap) { // builds small +/- minutes stepper
        TextView tv = new TextView(ctx);                                 // stepper button text view
        tv.setText(label);                                                // set the "-" or "+" glyph
        tv.setTypeface(null, Typeface.BOLD);                              // bold glyph
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);                  // glyph text size, sp
        tv.setTextColor(ThemeManager.getColor(ctx, R.color.text_default)); // theme-resolved glyph color
        tv.setGravity(Gravity.CENTER);                                    // center glyph
        tv.setClickable(true);                                            // make button tappable
        tv.setFocusable(true);                                            // allow button to receive focus
        GradientDrawable bg = new GradientDrawable();                     // stepper button background
        bg.setColor(rowFill);                                             // lifted surface fill
        bg.setCornerRadius(6 * dp);                                       // rounded stepper button corners
        bg.setStroke((int) dp, strokeCol);                                // subtle themed border
        tv.setBackground(bg);                                             // apply stepper button background
        int size = (int) (28 * dp);                                       // fixed square size, px
        tv.setLayoutParams(new LinearLayout.LayoutParams(size, size));   // apply fixed square layout params
        tv.setOnClickListener(v -> onTap.run());                          // tapping the button fires the caller's action
        return tv;                                                        // return the finished stepper button
    }

    /**
     * Clamps + commits a new Parfum minutes value and pushes it into both
     * the value display and the slider - mirrors ParfumPopup._setMinutes().
     *
     * @param v             Requested minutes (any int - clamped here).
     * @param minutesHolder Single-element mutable holder for the live value.
     * @param valueView     The minutes TextView to update.
     * @param slider        The 1-360 SeekBar to sync.
     * @returns void — updates {@code minutesHolder}, the label, and the slider.
     */
    private void _setParfumMinutes(int v, int[] minutesHolder, TextView valueView, SeekBar slider) { // clamps/commits new minutes value
        minutesHolder[0] = Math.max(PARFUM_MIN_MINUTES, Math.min(PARFUM_MAX_MINUTES, v)); // clamp requested value into valid range
        valueView.setText(String.valueOf(minutesHolder[0]));              // sync the value display
        slider.setProgress(minutesHolder[0] - PARFUM_MIN_MINUTES);        // sync the slider position
    }

    /**
     * Re-paints the CONTINUOUS/10 SEC mode chips so only the selected one
     * shows the accent fill - mirrors ParfumPopup._refreshModeButtons().
     *
     * @param chips       All mode chips, parallel to DataSend.PARFUM_MODES.
     * @param selectedIdx Currently-selected index.
     * @param accent      Selected fill/border/text colour.
     * @param rowFill     Unselected fill colour.
     * @param strokeCol   Unselected border colour.
     * @param titleCol    Unselected text colour.
     * @param dp          Display density factor.
     * @returns void — repaints each chip's background/text color.
     */
    private void _refreshParfumModeChips(TextView[] chips, int selectedIdx, int accent,
                                          int rowFill, int strokeCol, int titleCol, float dp) { // repaints mode chip selection
        for (int i = 0; i < chips.length; i++) {                         // walk every mode chip
            boolean sel = (i == selectedIdx);                             // whether this chip is the selected mode
            GradientDrawable bg = new GradientDrawable();                 // this chip's background
            bg.setCornerRadius(8 * dp);                                   // rounded chip corners
            bg.setColor(sel ? accent : rowFill);                          // filled with accent if selected, lifted fill otherwise
            bg.setStroke((int) dp, sel ? accent : strokeCol);             // accent border if selected, subtle border otherwise
            chips[i].setBackground(bg);                                    // apply the repainted background
            chips[i].setTextColor(sel ? ThemeManager.getColor(ctx, R.color.wheel_label_text) : titleCol); // ink that reads on accent if selected
        }
    }

    /**
     * Reads the last minutes/mode actually sent via START, persisted in
     * SharedPreferences (see PARFUM_PREFS_NAME) - falls back to
     * PARFUM_DEFAULT_MINUTES/PARFUM_DEFAULT_MODE the very first time this
     * has ever been opened.
     *
     * @returns A two-element {minutes, mode} array.
     */
    private int[] _loadLastParfumSettings() {                          // reads last minutes/mode from prefs
        android.content.SharedPreferences sp =
                ctx.getSharedPreferences(PARFUM_PREFS_NAME, Context.MODE_PRIVATE); // open the Parfum prefs file
        int minutes = sp.getInt(PARFUM_PREF_MINUTES, PARFUM_DEFAULT_MINUTES); // read saved minutes, default if absent
        int mode    = sp.getInt(PARFUM_PREF_MODE, PARFUM_DEFAULT_MODE);   // read saved mode, default if absent
        minutes = Math.max(PARFUM_MIN_MINUTES, Math.min(PARFUM_MAX_MINUTES, minutes)); // clamp minutes into valid range
        mode    = Math.max(0, Math.min(DataSend.PARFUM_MODES.length - 1, mode)); // clamp mode into valid range
        return new int[]{minutes, mode};                                  // return the validated pair
    }

    /**
     * Persists the minutes/mode just sent via START, so the accordion
     * opens pre-filled with it next time (see _loadLastParfumSettings()).
     *
     * @param minutes Minutes just sent.
     * @param mode    Mode index just sent.
     * @returns void — writes to SharedPreferences as a side effect.
     */
    private void _saveLastParfumSettings(int minutes, int mode) {      // persists last-sent minutes/mode
        ctx.getSharedPreferences(PARFUM_PREFS_NAME, Context.MODE_PRIVATE) // open the Parfum prefs file
                .edit()                                                    // begin an edit transaction
                .putInt(PARFUM_PREF_MINUTES, minutes)                     // write the sent minutes value
                .putInt(PARFUM_PREF_MODE, mode)                           // write the sent mode index
                .apply();                                                  // commit asynchronously
    }

    /**
     * Formats a minute count as "Xh Ym" (or just "Ym" under an hour).
     *
     * @param totalMin Duration in minutes, &gt;= 0.
     * @returns The formatted duration string.
     */
    private String _fmtDuration(int totalMin) {                        // formats minutes as "Xh Ym"
        if (totalMin < 60) return totalMin + "m";                        // under an hour: just minutes
        int h = totalMin / 60;                                            // whole hours
        int m = totalMin % 60;                                            // remaining minutes
        return m == 0 ? (h + "h") : (h + "h " + m + "m");                // omit "0m" when the hours are exact
    }

    /**
     * Builds one label/value row inside the stats box.
     *
     * @param label    Left-aligned caption.
     * @param value    Right-aligned value.
     * @param titleCol Text colour for both.
     * @param dp       Display density factor.
     * @returns The built stat row.
     */
    private LinearLayout _statRow(String label, String value, int titleCol, float dp) { // builds one label/value stat row
        return _statRow(label, value, titleCol, titleCol, dp);           // delegate to the 5-arg overload with equal colors
    }

    /**
     * Builds one label/value row inside the stats box, with the value
     * colour overridable independently of the label - used to tint "Since
     * refill" with the header's accent colour so the running-time number
     * still stands out within the box without needing a separate headline
     * outside it.
     *
     * @param label    Left-aligned caption.
     * @param value    Right-aligned value.
     * @param valueCol Text colour for the value only.
     * @param titleCol Text colour for the label (and the value's fallback).
     * @param dp       Display density factor.
     * @returns The built stat row.
     */
    private LinearLayout _statRow(String label, String value, int valueCol, int titleCol, float dp) { // stat row with distinct value color
        LinearLayout row = new LinearLayout(ctx);                        // this stat row's horizontal container
        row.setOrientation(LinearLayout.HORIZONTAL);                     // lay label and value side by side
        row.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)); // full width, wrap height
        row.setPadding(0, (int) (3 * dp), 0, (int) (3 * dp));            // small vertical padding per row

        TextView labelTv = new TextView(ctx);                            // left-aligned caption text view
        labelTv.setText(label);                                           // set the caption text
        labelTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);             // caption text size, sp
        labelTv.setTextColor(titleCol);                                   // caption uses the label color
        labelTv.setAlpha(0.65f);                                          // muted caption
        labelTv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)); // fills remaining row space
        row.addView(labelTv);                                             // add caption to row

        TextView valueTv = new TextView(ctx);                            // right-aligned value text view
        valueTv.setText(value);                                           // set the value text
        valueTv.setTypeface(null, Typeface.BOLD);                        // bold value text
        valueTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);             // value text size, sp
        valueTv.setTextColor(valueCol);                                   // value uses the (possibly distinct) value color
        valueTv.setGravity(Gravity.END);                                  // right-align value text
        row.addView(valueTv);                                             // add value to row

        return row;                                                       // return the finished stat row
    }

    /**
     * Builds the hairline divider between the estimate and the stats box.
     *
     * @param dp        Display density factor.
     * @param strokeCol Divider colour.
     * @returns The divider view.
     */
    private View _buildDivider(float dp, int strokeCol) {              // builds a thin divider line
        View line = new View(ctx);                                       // the divider view
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (1 * dp)); // full width, 1dp tall
        line.setLayoutParams(lp);                                         // apply layout params
        line.setBackgroundColor(strokeCol);                               // apply the passed-in divider color
        return line;                                                      // return the finished divider view
    }

    /**
     * Dims the window behind the popup card (dialog-style backdrop).
     *
     * @param p The shown PopupWindow whose backdrop gets dimmed.
     * @returns void — updates the popup's window layout params as a side effect.
     */
    private void _dimBehind(PopupWindow p) {                            // applies the FLAG_DIM_BEHIND window flag
        View root = p.getContentView().getRootView();                    // popup's root view, holds the window layout params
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

    /**
     * Linear ARGB blend from a toward b by t (0..1).
     *
     * @param a Start color.
     * @param b Target color.
     * @param t Blend factor.
     * @returns The blended ARGB color.
     */
    private int _blend(int a, int b, float t) {                        // linear ARGB blend of two colors
        int aA = (a >> 24) & 0xFF, aR = (a >> 16) & 0xFF, aG = (a >> 8) & 0xFF, aB = a & 0xFF; // decompose color a's channels
        int bA = (b >> 24) & 0xFF, bR = (b >> 16) & 0xFF, bG = (b >> 8) & 0xFF, bB = b & 0xFF; // decompose color b's channels
        return ((int) (aA + (bA - aA) * t) << 24)                        // blended alpha channel
             | ((int) (aR + (bR - aR) * t) << 16)                        // blended red channel
             | ((int) (aG + (bG - aG) * t) << 8)                         // blended green channel
             |  (int) (aB + (bB - aB) * t);                              // blended blue channel
    }
}

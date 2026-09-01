package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.app.Activity;                                          // used to check finishing/destroyed state before showing
import android.content.Context;                                       // Android context for resources/services
import android.graphics.Typeface;                                     // bold typeface for title/labels
import android.graphics.drawable.ColorDrawable;                       // transparent PopupWindow background
import android.graphics.drawable.GradientDrawable;                    // rounded card/badge/dot/button backgrounds
import android.util.TypedValue;                                       // sp-unit text size helper
import android.view.Gravity;                                          // text alignment and popup placement
import android.view.MotionEvent;                                      // ACTION_OUTSIDE detection for the touch interceptor
import android.view.View;                                             // generic view type (badge, dots, anchor)
import android.view.WindowManager;                                    // BadTokenException handling and dim/touch-modal flags
import android.view.animation.DecelerateInterpolator;                 // entrance animation easing
import android.widget.LinearLayout;                                   // vertical/horizontal layout containers
import android.widget.PopupWindow;                                    // the popup window itself
import android.widget.TextView;                                       // title/subtitle/button text views

import java.util.ArrayList;                                            // (unused import kept from original file)
import java.util.List;                                                 // issue list type

/**
 * File:        StartupIssuesPopup.java
 * Description: Paged "one issue at a time" card shown on app open
 *              whenever the SmartTV/diffuser is reporting a refill need
 *              or an active fault - never on a clean/nominal state.
 *              Unlike DiffuserUsagePopup (on-demand, dismiss-anywhere),
 *              this is re-shown on every single app open while the
 *              underlying condition persists, so it deliberately does NOT
 *              block outside-tap the way DiffuserUsagePopup does: the
 *              whole point is the user can't miss it, so it can only be
 *              closed via CLOSE or by paging through every issue (see
 *              _show() for the outside-touch lockout, mirroring
 *              UpdatePopup._show()'s belt-and-suspenders approach).
 *
 *              Card layout, one issue in view at a time:
 *                ( colored circle )
 *                  Issue title
 *                  Issue subtitle
 *                   . . .            &lt;- page dots, current issue highlighted
 *                [ BACK ]  [ NEXT ]  &lt;- NEXT becomes CLOSE on the last issue
 *
 *              Usage (see MainActivity._checkStartupIssues()):
 *                List&lt;Issue&gt; issues = ...;
 *                if (!issues.isEmpty()) new StartupIssuesPopup(Main).show(anchor, issues);
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class StartupIssuesPopup {                                     // paged one-issue-at-a-time startup warning card

    private static final int CARD_WIDTH_DP = 250;                    // fixed card width, dp
    private static final float DIM_AMOUNT = 0.45f;                   // backdrop dim amount behind the card

    /** One issue: what to show, and the accent colour (severity) to tint it with. */
    public static class Issue {                                      // one paged issue's title/subtitle/severity color
        public final String title;                                    // issue headline
        public final String subtitle;                                  // issue detail text
        public final int accentColorRes;                               // severity accent color resource

        /**
         * Creates one issue's data.
         *
         * @param title          Issue headline.
         * @param subtitle       Issue detail text.
         * @param accentColorRes Severity accent color resource.
         */
        public Issue(String title, String subtitle, int accentColorRes) { // stores this issue's title/subtitle/color
            this.title = title;                                        // save headline
            this.subtitle = subtitle;                                  // save detail text
            this.accentColorRes = accentColorRes;                      // save severity color resource
        }
    }

    private final Context ctx;                                        // owning context, used for resources/theming/services
    private PopupWindow popup;                                        // the currently shown popup instance, if any

    /**
     * Creates the popup helper bound to a context.
     *
     * @param ctx Android context used for resources, theming, and services.
     */
    public StartupIssuesPopup(Context ctx) {                        // stores the owning context
        this.ctx = ctx;                                                // save context for later use in show()
    }

    /**
     * Builds and shows the paged issue card.
     *
     * @param anchor Any attached view - used only as the window token.
     * @param issues Issues to page through, in display order.
     * @returns void — displays the popup as a side effect.
     */
    public void show(View anchor, List<Issue> issues) {             // builds and shows paged issue card
        if (issues == null || issues.isEmpty()) return;                // nothing to show without at least one issue
        if (anchor.getWindowToken() == null) return;                   // anchor is detached, can't show safely
        if (ctx instanceof Activity) {                                  // context is an Activity, can check lifecycle state
            Activity act = (Activity) ctx;                              // cast for lifecycle checks
            if (act.isFinishing() || act.isDestroyed()) return;         // activity is going away, don't show
        }

        float dp = ctx.getResources().getDisplayMetrics().density;      // density for dp-to-px conversions
        int titleCol  = ThemeManager.getColor(ctx, R.color.skbar_settings_title); // theme-resolved title/subtitle color
        int cardBgCol = ThemeManager.getColor(ctx, R.color.skbar_whole_settings); // theme-resolved card background color
        int strokeCol = ThemeManager.getColor(ctx, R.color.stroke_line_color); // theme-resolved default border color
        int rowFill   = _blend(cardBgCol, 0xFFFFFFFF, 0.07f);           // slightly lifted surface for BACK button/dots

        LinearLayout card = new LinearLayout(ctx);                     // root vertical card container
        card.setOrientation(LinearLayout.VERTICAL);                    // stack badge/title/subtitle/dots/nav vertically
        card.setPadding((int) (20 * dp), (int) (22 * dp), (int) (20 * dp), (int) (18 * dp)); // card inner padding
        GradientDrawable cardBg = new GradientDrawable();               // rounded card background
        cardBg.setColor(cardBgCol);                                     // fill with theme-resolved card color
        cardBg.setCornerRadius(16 * dp);                                 // uniform rounded corners
        cardBg.setStroke((int) dp, strokeCol);                          // thin themed border
        card.setBackground(cardBg);                                     // apply card background
        card.setClipToOutline(true);                                    // clip content to the rounded outline

        View badge = new View(ctx);                                    // severity-colored circular badge
        int badgeSize = (int) (48 * dp);                                // fixed badge diameter, px
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(badgeSize, badgeSize); // fixed square size
        badgeLp.gravity = Gravity.CENTER_HORIZONTAL;                    // center the badge horizontally
        badge.setLayoutParams(badgeLp);                                  // apply layout params
        card.addView(badge);                                             // add badge to card

        TextView titleTv = new TextView(ctx);                           // issue title text view
        titleTv.setTypeface(null, Typeface.BOLD);                       // bold title
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);           // title text size, sp
        titleTv.setGravity(Gravity.CENTER);                              // center title text
        titleTv.setPadding(0, (int) (12 * dp), 0, (int) (4 * dp));     // vertical padding around title
        card.addView(titleTv);                                          // add title to card

        TextView subTv = new TextView(ctx);                             // issue subtitle text view
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);             // subtitle text size, sp
        subTv.setTextColor(titleCol);                                   // theme-resolved subtitle color
        subTv.setAlpha(0.75f);                                          // slightly muted subtitle
        subTv.setGravity(Gravity.CENTER);                                // center subtitle text
        card.addView(subTv);                                             // add subtitle to card

        LinearLayout dotsRow = new LinearLayout(ctx);                  // horizontal row of page-indicator dots
        dotsRow.setOrientation(LinearLayout.HORIZONTAL);                // lay dots side by side
        dotsRow.setGravity(Gravity.CENTER);                              // center the dots row
        LinearLayout.LayoutParams dotsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT); // wrap content size
        dotsLp.gravity = Gravity.CENTER_HORIZONTAL;                      // center the row horizontally
        dotsLp.setMargins(0, (int) (14 * dp), 0, (int) (14 * dp));     // vertical spacing around the dots row
        dotsRow.setLayoutParams(dotsLp);                                 // apply layout params
        View[] dots = new View[issues.size()];                          // one dot view per issue
        for (int i = 0; i < issues.size(); i++) {                       // walk every issue to build its dot
            View dot = new View(ctx);                                    // this page's dot view
            int dotSize = (int) (6 * dp);                                // fixed dot diameter, px
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dotSize, dotSize); // fixed square size
            if (i > 0) dLp.setMargins((int) (4 * dp), 0, 0, 0);         // gap between dots, except before the first
            dot.setLayoutParams(dLp);                                    // apply layout params
            GradientDrawable dBg = new GradientDrawable();               // this dot's background drawable
            dBg.setShape(GradientDrawable.OVAL);                         // dot is a circle
            dot.setBackground(dBg);                                      // apply dot background (color set later in render())
            dots[i] = dot;                                               // remember this dot for later repainting
            dotsRow.addView(dot);                                        // add dot to the row
        }
        // Only show the dots row when there's more than one issue to page through.
        dotsRow.setVisibility(issues.size() > 1 ? View.VISIBLE : View.GONE); // hide dots entirely for a single issue
        card.addView(dotsRow);                                           // add dots row to card

        LinearLayout navRow = new LinearLayout(ctx);                   // horizontal BACK/NEXT navigation row
        navRow.setOrientation(LinearLayout.HORIZONTAL);                 // lay nav buttons side by side
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        navRow.setLayoutParams(navLp);                                   // apply layout params

        TextView backBtn = _navButton(dp, "BACK", rowFill, strokeCol, titleCol, false); // outlined BACK button
        TextView nextBtn = _navButton(dp, issues.size() > 1 ? "NEXT" : "CLOSE", 0, 0, 0, true); // primary NEXT/CLOSE button (tinted below)
        _tintPrimaryButton(nextBtn, dp);                                 // fill the primary button with the theme accent

        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f); // equal-share width
        LinearLayout.LayoutParams nextLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f); // equal-share width
        nextLp.setMargins((int) (8 * dp), 0, 0, 0);                    // gap after the BACK button
        backBtn.setLayoutParams(backLp);                                 // apply layout params
        nextBtn.setLayoutParams(nextLp);                                 // apply layout params
        backBtn.setVisibility(issues.size() > 1 ? View.VISIBLE : View.GONE); // hide BACK entirely for a single issue

        navRow.addView(backBtn);                                        // add BACK button to nav row
        navRow.addView(nextBtn);                                        // add NEXT/CLOSE button to nav row
        card.addView(navRow);                                           // add nav row to card

        final int[] indexHolder = {0};                                  // current page index, mutable for the lambdas
        Runnable render = () -> {                                        // repaints the card for the current page index
            Issue issue = issues.get(indexHolder[0]);                    // the currently displayed issue
            int accent = ContextCompat_getColor(issue.accentColorRes);   // this issue's severity accent color
            GradientDrawable badgeBg = new GradientDrawable();           // repainted badge background
            badgeBg.setShape(GradientDrawable.OVAL);                     // badge is a circle
            badgeBg.setColor(accent);                                    // fill with this issue's accent
            badge.setBackground(badgeBg);                                // apply repainted badge
            titleTv.setText(issue.title);                                // update the title text
            titleTv.setTextColor(accent);                                // color the title with the accent
            subTv.setText(issue.subtitle);                               // update the subtitle text
            for (int i = 0; i < dots.length; i++) {                      // walk every page dot
                GradientDrawable dBg = (GradientDrawable) dots[i].getBackground(); // this dot's background drawable
                dBg.setColor(i == indexHolder[0] ? accent : rowFill);    // current page's dot gets the accent, others get the muted fill
            }
            nextBtn.setText(indexHolder[0] == issues.size() - 1 ? "CLOSE" : "NEXT"); // last page shows CLOSE instead of NEXT
        };
        render.run();                                                    // initial paint for the first issue

        backBtn.setOnClickListener(v -> {                                // tapping BACK moves to the previous page, wrapping
            indexHolder[0] = (indexHolder[0] - 1 + issues.size()) % issues.size(); // wrap to the last page from the first
            render.run();                                                 // repaint for the new page
        });
        nextBtn.setOnClickListener(v -> {                                // tapping NEXT/CLOSE advances or dismisses
            if (indexHolder[0] == issues.size() - 1) {                   // already on the last page
                if (popup != null) popup.dismiss();                      // CLOSE: dismiss the popup
            } else {                                                      // not yet on the last page
                indexHolder[0] = (indexHolder[0] + 1) % issues.size();   // advance to the next page
                render.run();                                             // repaint for the new page
            }
        });

        int widthPx = (int) (CARD_WIDTH_DP * dp);                        // fixed card width in px
        popup = new PopupWindow(card, widthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true); // build focusable popup around the card
        // Deliberately NOT dismissible by tapping outside - see class doc.
        // Mirrors UpdatePopup._show()'s belt-and-suspenders lockout: an
        // outside-tap swallow via setTouchInterceptor() on top of
        // setOutsideTouchable(false)/_blockOutsideTouches(), since the
        // latter two alone weren't reliably enough to stop an outside tap
        // from dismissing UpdatePopup on-device.
        popup.setOutsideTouchable(false);                                 // popup shouldn't dismiss on a stray outside tap
        popup.setTouchInterceptor((v, event) -> event.getActionMasked() == MotionEvent.ACTION_OUTSIDE); // swallow outside taps entirely
        popup.setFocusable(true);                                         // popup can receive focus/back-press
        popup.setBackgroundDrawable(new ColorDrawable(0));                // transparent popup background (card supplies its own)
        popup.setElevation(16 * dp);                                      // shadow elevation for the popup
        try {
            popup.showAtLocation(anchor, Gravity.CENTER, 0, 0);          // show dead-center over the anchor's window
        } catch (WindowManager.BadTokenException e) {
            return;
        }

        _dimBehind(popup);                                                // dim the window behind the popup
        _blockOutsideTouches(popup);                                      // make the card the only touchable element
        _animateIn(card);                                                 // play scale/fade entrance animation
    }

    /**
     * Thin ContextCompat.getColor wrapper.
     *
     * @param colorRes Color resource id to resolve.
     * @returns The resolved color.
     */
    private int ContextCompat_getColor(int colorRes) {              // thin color resolution wrapper
        return androidx.core.content.ContextCompat.getColor(ctx, colorRes); // resolves the resource via ContextCompat
    }

    /**
     * Builds one BACK/NEXT/CLOSE navigation button.
     *
     * @param dp        Display density.
     * @param text      Button label text.
     * @param fill      Fill color (unused when {@code primary} is true).
     * @param strokeCol Border color (unused when {@code primary} is true).
     * @param textCol   Text color (unused when {@code primary} is true).
     * @param primary   True for the primary (accent-filled) button, styled separately via {@link #_tintPrimaryButton}.
     * @returns The built, clickable nav button.
     */
    private TextView _navButton(float dp, String text, int fill, int strokeCol, int textCol, boolean primary) { // builds BACK/NEXT/CLOSE nav button
        TextView btn = new TextView(ctx);                                // this button's text view
        btn.setText(text);                                                 // set the button label
        btn.setAllCaps(true);                                             // force uppercase display
        btn.setLetterSpacing(0.06f);                                      // slight letter spacing for button style
        btn.setTypeface(null, Typeface.BOLD);                             // bold button label
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);                 // button text size, sp
        btn.setGravity(Gravity.CENTER);                                   // center button label
        btn.setPadding(0, (int) (10 * dp), 0, (int) (10 * dp));          // vertical padding around button label
        btn.setClickable(true);                                           // make button tappable
        btn.setFocusable(true);                                           // allow button to receive focus
        if (!primary) {                                                    // secondary (outlined) button style
            btn.setTextColor(textCol);                                    // apply the passed-in text color
            GradientDrawable bg = new GradientDrawable();                 // outlined background drawable
            bg.setColor(fill);                                            // lifted surface fill
            bg.setCornerRadius(10 * dp);                                   // rounded button corners
            bg.setStroke((int) dp, strokeCol);                            // thin themed border
            btn.setBackground(bg);                                        // apply the outlined background
        }
        return btn;                                                        // return the finished button (primary styling applied separately)
    }

    /**
     * Fills the primary (NEXT/CLOSE) button once render() knows the
     * current issue's accent colour.
     *
     * @param btn The primary button to style.
     * @param dp  Display density.
     * @returns void — applies the accent-filled background/text color.
     */
    private void _tintPrimaryButton(TextView btn, float dp) {       // fills primary button with theme accent
        GradientDrawable bg = new GradientDrawable();                    // primary button background
        bg.setColor(ThemeManager.getColor(ctx, R.color.tab_active_tint)); // theme wash accent fill
        bg.setCornerRadius(10 * dp);                                       // rounded button corners
        btn.setBackground(bg);                                            // apply the filled background
        btn.setTextColor(ThemeManager.getColor(ctx, R.color.skbar_settings_title)); // theme-resolved button text color
    }

    /**
     * Dims the window behind the card.
     *
     * @param p Popup whose host window should be dimmed.
     * @returns void — updates the popup's window layout params as a side effect.
     */
    private void _dimBehind(PopupWindow p) {                            // dims window behind the card
        View root = p.getContentView().getRootView();                    // popup's root view, holds the window layout params
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE); // system window manager service
        if (wm == null || !(root.getLayoutParams() instanceof WindowManager.LayoutParams)) return; // can't dim without a real window
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) root.getLayoutParams(); // cast to window layout params
        lp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;          // enable dim-behind flag
        lp.dimAmount = DIM_AMOUNT;                                        // set dim strength
        wm.updateViewLayout(root, lp);                                    // apply updated layout params
    }

    /**
     * See UpdatePopup._blockOutsideTouches() for why this is needed
     * alongside setOutsideTouchable(false).
     *
     * @param p Popup whose window should become touch-modal.
     * @returns void — clears the not-touch-modal flag as a side effect.
     */
    private void _blockOutsideTouches(PopupWindow p) {                  // clears not-touch-modal flag for exclusivity
        View root = p.getContentView().getRootView();                    // popup's root view, holds the window layout params
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE); // system window manager service
        if (wm == null || !(root.getLayoutParams() instanceof WindowManager.LayoutParams)) return; // can't adjust without a real window
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) root.getLayoutParams(); // cast to window layout params
        lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;    // clear the flag, making the card touch-exclusive
        wm.updateViewLayout(root, lp);                                    // apply updated layout params
    }

    /**
     * Plays a scale + fade entrance animation on the card.
     *
     * @param card The card view to animate in.
     * @returns void — starts an animation as a side effect.
     */
    private void _animateIn(View card) {                                // scale/fade entrance animation
        card.setScaleX(0.88f);                                           // start slightly shrunk horizontally
        card.setScaleY(0.88f);                                           // start slightly shrunk vertically
        card.setAlpha(0f);                                                // start fully transparent
        card.animate().scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(160).setInterpolator(new DecelerateInterpolator()).start(); // animate to full size/opacity, decelerating
    }

    /**
     * Linearly blends two ARGB colors.
     *
     * @param a Start color.
     * @param b Target color.
     * @param t Blend factor, 0 returns {@code a}, 1 returns {@code b}.
     * @returns The blended ARGB color.
     */
    private int _blend(int a, int b, float t) {                        // linear ARGB blend
        int aA = (a >> 24) & 0xFF, aR = (a >> 16) & 0xFF, aG = (a >> 8) & 0xFF, aB = a & 0xFF; // decompose color a's channels
        int bA = (b >> 24) & 0xFF, bR = (b >> 16) & 0xFF, bG = (b >> 8) & 0xFF, bB = b & 0xFF; // decompose color b's channels
        return ((int) (aA + (bA - aA) * t) << 24)                        // blended alpha channel
             | ((int) (aR + (bR - aR) * t) << 16)                        // blended red channel
             | ((int) (aG + (bG - aG) * t) << 8)                         // blended green channel
             |  (int) (aB + (bB - aB) * t);                              // blended blue channel
    }
}

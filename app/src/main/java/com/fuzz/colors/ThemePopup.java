package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.app.Activity;                                          // used to check finishing/destroyed state before showing
import android.content.Context;                                       // Android context for resources/services
import android.graphics.Color;                                        // TRANSPARENT constant for unselected ray stroke
import android.graphics.Typeface;                                     // bold typeface for the centre disc label
import android.graphics.drawable.ColorDrawable;                       // transparent PopupWindow background
import android.graphics.drawable.GradientDrawable;                    // ray/centre-disc/panel backgrounds
import android.util.TypedValue;                                       // sp-unit text size helper
import android.view.Gravity;                                          // text alignment and popup placement
import android.view.MotionEvent;                                      // touch event handling on the wheel
import android.view.View;                                             // generic view type (rays, centre disc)
import android.view.ViewGroup;                                        // parent type for ray hit-testing
import android.view.WindowManager;                                    // BadTokenException handling and dim-behind flag
import android.widget.FrameLayout;                                    // absolute-positioned wheel/disc containers
import android.widget.LinearLayout;                                   // vertical frame around the wheel and hint
import android.widget.PopupWindow;                                    // the popup window itself
import android.widget.TextView;                                       // hint text and centre disc label

import android.animation.ArgbEvaluator;                                // interpolates panel colors during cross-fade
import android.animation.ValueAnimator;                                // drives the panel background cross-fade
import androidx.core.content.ContextCompat;                           // resolves color resources

import java.util.ArrayList;                                            // backing list type for hues/pals
import java.util.List;                                                 // list type for hues/pals

/**
 * File:        ThemePopup.java
 * Description: THEME button popup, "Sunburst" layout. Themes fan out as
 *              coloured rays around a live centre preview: the inner ring
 *              holds the HUES, the outer ring the PALETTES. Tapping a ray
 *              applies that theme instantly (old ray de-rings -> new ray
 *              gets a white ring + scales up), morphs the centre disc to
 *              the new gradient/name, cross-fades the panel background, and
 *              keeps the popup open. Same public surface as the old list
 *              version, so SettingsManager needs no changes.
 *
 *              Usage (see SettingsManager._setupButtons()):
 *                new ThemePopup(Main).show(SET_BTN_Theme, chosen ->
 *                    applyTheme(chosen));
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class ThemePopup {                                             // sunburst-wheel theme picker popup

    public interface OnThemePicked {                                  // callback fired when a theme ray is picked
        void onPicked(ThemeManager.Theme theme);
    }

    private final Context ctx;                                        // owning context, used for resources/theming/services
    private PopupWindow popup;                                        // the currently shown popup instance, if any

    private GradientDrawable panelBg;                                 // outer-frame drawable, re-tinted live on every theme pick
    private float dp;                                                 // cached density multiplier, set in show(), reused throughout

    private final ThemeManager.Theme[] active = {null};               // currently-active theme, single-element mutable holder

    private final List<ThemeManager.Theme> hues = new ArrayList<>();  // single-hue themes, inner ring
    private final List<ThemeManager.Theme> pals = new ArrayList<>();  // two-hue palette themes, outer ring

    private View             selectedRay;                             // the currently-highlighted ray view
    private GradientDrawable  centreBg;                                // centre disc gradient background
    private TextView          centreLabel;                             // centre disc theme-name label

    /**
     * Creates the popup helper bound to a context.
     *
     * @param ctx Android context used for resources, theming, and services.
     */
    public ThemePopup(Context ctx) {                                  // stores the owning context
        this.ctx = ctx;                                                // save context for later use in show()
    }

    /**
     * Builds and shows the sunburst wheel, dead-center over the window.
     *
     * @param anchor   The THEME button - popup is centred over the window.
     * @param callback Fired with the tapped theme; popup stays open until outside tap.
     * @returns void — displays the popup as a side effect.
     */
    public void show(View anchor, OnThemePicked callback) {           // builds and displays the sunburst theme wheel
        // Guards against WindowManager.BadTokenException if the anchor's
        // activity finished (or the view detached) before this ran - see
        // ColorWheelPopup.show() for the full explanation.
        if (anchor.getWindowToken() == null) return;                   // anchor is detached, can't show safely
        if (ctx instanceof Activity) {                                  // context is an Activity, can check lifecycle state
            Activity act = (Activity) ctx;                              // cast for lifecycle checks
            if (act.isFinishing() || act.isDestroyed()) return;         // activity is going away, don't show
        }

        dp        = ctx.getResources().getDisplayMetrics().density;     // density for dp-to-px conversions
        active[0] = ThemeManager.getCurrentTheme(ctx);                  // seed active theme from persisted preference

        for (ThemeManager.Theme t : ThemeManager.Theme.values())        // walk every defined theme
            (t.isPalette() ? pals : hues).add(t);                       // sort into palette or single-hue list

        // -- Sunburst wheel (fixed square, rays positioned by trig) -------
        int wheelPx = (int) (220 * dp);                                 // fixed wheel square size, px
        float cx = wheelPx / 2f, cy = wheelPx / 2f;                     // wheel center coordinates

        FrameLayout wheel = new FrameLayout(ctx);                       // absolute-positioned container for rays + centre disc
        wheel.setLayoutParams(new LinearLayout.LayoutParams(wheelPx, wheelPx)); // fixed square size

        // Centre preview disc (built first so rays overlap toward it, not over).
        wheel.addView(_buildCentre(cx, cy));                            // add the live centre preview disc

        // Inner ring = HUES.
        int nH = hues.size();                                           // number of single-hue themes
        for (int i = 0; i < nH; i++)                                    // walk every hue theme
            wheel.addView(_buildRay(hues.get(i), (int) (10 * dp), (int) (21 * dp),
                    360f / nH * i, 56 * dp, cx, cy));                    // place evenly around the inner ring

        // Outer ring = PALETTES.
        int nP = pals.size();                                           // number of palette themes
        for (int i = 0; i < nP; i++)                                    // walk every palette theme
            wheel.addView(_buildRay(pals.get(i), (int) (15 * dp), (int) (26 * dp),
                    360f / nP * i, 90 * dp, cx, cy));                    // place evenly around the outer ring

        _updateCentre(active[0]);   // seed the centre with the active theme

        // Scrub across the wheel: tap OR drag over any ray applies it
        // instantly, live, as the finger moves - not just on release. Rays
        // themselves aren't clickable (no OnClickListener), so this parent
        // touch listener always sees the gesture instead of a child ray
        // claiming the DOWN event first.
        wheel.setOnTouchListener((v, event) -> {                        // parent touch listener drives scrub selection
            switch (event.getActionMasked()) {                          // dispatch on touch action type
                case MotionEvent.ACTION_DOWN:                           // finger just went down
                case MotionEvent.ACTION_MOVE: {                          // or finger moved
                    View ray = _findNearestRay(wheel, event.getX(), event.getY()); // find the ray under the finger
                    if (ray != null) {                                   // a ray is close enough to count
                        ThemeManager.Theme t = (ThemeManager.Theme) ray.getTag(); // recover the ray's theme from its tag
                        if (t != active[0]) _pickTheme(ray, t, callback); // only re-pick if it's a different theme
                    }
                    return true;                                          // consume the event
                }
                case MotionEvent.ACTION_UP:                               // finger lifted
                case MotionEvent.ACTION_CANCEL:                           // gesture cancelled
                    return true;                                          // consume the event, nothing to do
            }
            return false;                                                 // let other actions fall through unconsumed
        });

        // -- Hint line ----------------------------------------------------
        TextView hint = new TextView(ctx);                              // instructional hint text below the wheel
        hint.setText("TAP OR DRAG  ·  INNER HUES  ·  OUTER PALETTES"); // hint text with middle-dot separators
        hint.setAllCaps(true);                                           // force uppercase display
        hint.setGravity(Gravity.CENTER);                                 // center hint text
        hint.setLetterSpacing(0.05f);                                    // slight letter spacing for label style
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8);                // small hint text size, sp
        hint.setTextColor(ContextCompat.getColor(ctx, R.color.skbar_section_text_color)); // muted section-text color
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        hlp.topMargin = (int) (6 * dp);                                  // small gap above hint
        hint.setLayoutParams(hlp);                                       // apply layout params

        // -- Static outer frame -------------------------------------------
        LinearLayout frame = new LinearLayout(ctx);                     // vertical frame holding wheel + hint
        frame.setOrientation(LinearLayout.VERTICAL);                    // stack wheel above hint
        frame.setGravity(Gravity.CENTER_HORIZONTAL);                     // center children horizontally
        frame.setPadding((int) (10 * dp), (int) (12 * dp), (int) (10 * dp), (int) (12 * dp)); // frame inner padding
        frame.addView(wheel);                                            // add the sunburst wheel
        frame.addView(hint);                                             // add the hint line below it

        panelBg = new GradientDrawable();                                // frame background, cross-faded on theme pick
        panelBg.setColor(ThemeManager.getColor(ctx, R.color.skbar_whole_settings)); // initial theme-resolved fill color
        panelBg.setCornerRadius(12 * dp);                                 // rounded frame corners
        panelBg.setStroke((int) (1 * dp), ThemeManager.getColor(ctx, R.color.stroke_line_color)); // initial themed border
        frame.setBackground(panelBg);                                    // apply frame background

        int widthPx = (int) (244 * dp);                                  // fixed popup width, px
        popup = new PopupWindow(frame,
                widthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true);  // build focusable popup around the frame
        popup.setOutsideTouchable(true);                                  // tapping outside dismisses the popup
        popup.setFocusable(true);                                         // popup can receive focus/back-press
        popup.setBackgroundDrawable(new ColorDrawable(0));                // transparent popup background (frame draws its own)
        popup.setElevation(16 * dp);                                      // shadow elevation for the popup
        try {
            popup.showAtLocation(anchor, Gravity.CENTER, 0, 0);          // show dead-center over the anchor's window
        } catch (WindowManager.BadTokenException e) {
            return; // activity finished in the gap between the checks above and here
        }
        _dimBehind(popup);                                                // dim the window behind the popup
    }

    /* ============================================================
     *  Centre preview disc
     * ============================================================ */

    /**
     * Builds the live centre disc, positioned dead-centre of the wheel.
     *
     * @param cx Wheel center x, px.
     * @param cy Wheel center y, px.
     * @returns The built centre disc view, with {@code centreBg}/{@code centreLabel} fields set.
     */
    private View _buildCentre(float cx, float cy) {                    // builds the centre preview disc
        int size = (int) (80 * dp);                                     // fixed disc diameter, px

        FrameLayout disc = new FrameLayout(ctx);                        // disc container holding background + label
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size); // fixed disc size
        lp.leftMargin = Math.round(cx - size / 2f);                     // center disc horizontally on the wheel
        lp.topMargin  = Math.round(cy - size / 2f);                     // center disc vertically on the wheel
        disc.setLayoutParams(lp);                                        // apply layout params

        centreBg = new GradientDrawable();                               // disc background, morphed on theme pick
        centreBg.setShape(GradientDrawable.OVAL);                        // disc is a circle
        centreBg.setStroke((int) (1 * dp), ThemeManager.getColor(ctx, R.color.stroke_line_color)); // thin themed border
        disc.setBackground(centreBg);                                    // apply disc background
        disc.setElevation(2 * dp);                                       // slight lift above the rays

        centreLabel = new TextView(ctx);                                 // theme name label inside the disc
        centreLabel.setAllCaps(true);                                    // force uppercase display
        centreLabel.setGravity(Gravity.CENTER);                          // center label text
        centreLabel.setMaxLines(2);                                      // allow wrapping to two lines
        centreLabel.setLetterSpacing(0.05f);                             // slight letter spacing for label style
        centreLabel.setTypeface(null, Typeface.BOLD);                    // bold label text
        centreLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);        // label text size, sp
        centreLabel.setTextColor(0xFFFFFFFF);                            // white label text
        centreLabel.setShadowLayer(3f, 0f, 1f, 0x99000000);              // subtle drop shadow for legibility
        centreLabel.setPadding((int) (6 * dp), 0, (int) (6 * dp), 0);   // horizontal padding to avoid clipping
        disc.addView(centreLabel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));                 // label fills the disc
        return disc;                                                     // return the finished centre disc
    }

    /**
     * Morphs the centre disc (gradient + name) to the given theme.
     *
     * @param t Theme to display on the centre disc.
     * @returns void — updates {@code centreBg}/{@code centreLabel} in place.
     */
    private void _updateCentre(ThemeManager.Theme t) {                 // repaints the centre disc for a theme
        int colA = t.accent(ctx);                                       // theme's primary accent color
        int colB = ThemeManager.rotate(ctx, R.color.skbar_settings_title, t.hueB); // theme's secondary-hue color
        centreBg.setColors(new int[]{colA, colB});                      // two-stop gradient from primary to secondary
        centreBg.setOrientation(GradientDrawable.Orientation.TL_BR);     // gradient runs top-left to bottom-right
        centreLabel.setText(t.label());                                  // update the disc's name label
    }

    /* ============================================================
     *  Rays
     * ============================================================ */

    /**
     * Builds one coloured ray. Positioned on its ring by polar maths, then
     * rotated so its rounded tip points outward.
     *
     * @param t        Theme this ray represents.
     * @param wPx      Ray footprint width, px.
     * @param hPx      Ray footprint height, px.
     * @param angleDeg Ray angle, clockwise from top, degrees.
     * @param radius   Ring radius, px.
     * @param cx       Wheel centre x, px.
     * @param cy       Wheel centre y, px.
     * @returns The built ray view, tagged with its {@link ThemeManager.Theme}.
     */
    private View _buildRay(ThemeManager.Theme t, int wPx, int hPx,
                           float angleDeg, float radius, float cx, float cy) { // builds one positioned/rotated ray view
        boolean sel = (t == active[0]);                                  // whether this ray is the active theme
        int accent  = t.accent(ctx);                                     // this theme's accent color

        View ray = new View(ctx);                                       // the ray's plain View (background does all drawing)
        GradientDrawable g = new GradientDrawable();                     // ray shape/fill drawable
        g.setColor(accent);                                               // fill with this theme's accent color
        float r = 9 * dp, s = 3 * dp;      // rounded tip (outer) / squarer base (inner)
        g.setCornerRadii(new float[]{r, r, r, r, s, s, s, s});           // rounded outer tip, squarer inner base
        if (sel) g.setStroke((int) (2 * dp), 0xFFFFFFFF);                // selected ray gets a white ring
        ray.setBackground(g);                                            // apply the ray drawable
        ray.setTag(t);                                                   // tag the view with its theme for hit-testing/picking

        // Polar placement around the centre.
        double rad = Math.toRadians(angleDeg);                           // convert angle to radians
        float x = cx + (float) (radius * Math.sin(rad));                // ray center x via polar coordinates
        float y = cy - (float) (radius * Math.cos(rad));                // ray center y via polar coordinates
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(wPx, hPx); // fixed ray footprint
        lp.leftMargin = Math.round(x - wPx / 2f);                       // position ray left edge
        lp.topMargin  = Math.round(y - hPx / 2f);                       // position ray top edge
        ray.setLayoutParams(lp);                                         // apply layout params
        ray.setRotation(angleDeg);         // point the tip radially outward
        if (sel) {                                                        // this ray represents the currently active theme
            ray.setScaleX(1.18f);                                         // start slightly enlarged
            ray.setScaleY(1.18f);                                         // start slightly enlarged
            ray.setElevation(4 * dp);                                     // lift above unselected rays
            selectedRay = ray;                                            // remember as the currently selected ray
        }

        return ray;                                                      // return the finished ray view
    }

    /**
     * Applies a newly-picked theme: re-rings the rays, morphs the centre
     * disc, cross-fades the panel, and fires the callback. Shared by both a
     * plain tap and a drag-scrub move, since both just mean "this ray is
     * now under the finger".
     *
     * @param ray      The newly-picked ray view.
     * @param t        The theme the ray represents.
     * @param callback Callback to notify with the picked theme.
     * @returns void — updates UI state and fires the callback as a side effect.
     */
    private void _pickTheme(View ray, ThemeManager.Theme t, OnThemePicked callback) { // applies a newly-picked theme
        ThemeManager.Theme prev = active[0];                             // remember the theme being replaced
        if (selectedRay != null) _setRaySelected(selectedRay, false);   // de-ring the previously selected ray
        active[0] = t;                                                   // update active theme reference
        selectedRay = ray;                                               // remember the newly selected ray
        _setRaySelected(ray, true);                                      // ring + scale up the newly picked ray
        _updateCentre(t);                                                 // morph centre disc to the new theme
        _animatePopupBg(prev, t);          // re-tint panel (before callback flips theme)
        if (callback != null) callback.onPicked(t);                      // notify caller of the picked theme
        _pulseCentre();                                                   // play a scale-bounce feedback pulse
    }

    /**
     * Finds the ray whose centre is nearest the given point (in wheel-local
     * coordinates), ignoring rotation - good enough for hit-testing since
     * rays are thin and evenly spaced around each ring. Returns null if
     * nothing is within a generous radius (finger off the wheel, e.g. over
     * the hint text below it).
     *
     * @param wheel  The wheel container to search.
     * @param touchX Touch x position, wheel-local coordinates.
     * @param touchY Touch y position, wheel-local coordinates.
     * @returns The nearest ray view within range, or null if none qualifies.
     */
    private View _findNearestRay(ViewGroup wheel, float touchX, float touchY) { // finds the ray nearest a touch point
        View nearest = null;                                              // closest ray found so far
        float bestDistSq = Float.MAX_VALUE;                              // squared distance to the closest ray so far

        for (int i = 0; i < wheel.getChildCount(); i++) {                // walk every child in the wheel
            View child = wheel.getChildAt(i);                            // this child view
            if (!(child.getTag() instanceof ThemeManager.Theme)) continue; // skip centre disc

            float ccx = child.getX() + child.getWidth()  / 2f;           // this ray's center x
            float ccy = child.getY() + child.getHeight() / 2f;           // this ray's center y
            float dx = touchX - ccx, dy = touchY - ccy;                  // offset from touch to ray center
            float distSq = dx * dx + dy * dy;                            // squared distance (avoids sqrt)
            if (distSq < bestDistSq) {                                   // this ray is closer than the current best
                bestDistSq = distSq;                                      // update best distance
                nearest = child;                                          // update nearest ray
            }
        }

        float maxDist = 130 * dp; // generous - comfortably covers the outer ring
        return (nearest != null && bestDistSq < maxDist * maxDist) ? nearest : null; // only return if within range
    }

    /**
     * Toggles a ray's selected look: white ring + scale-up + lift.
     *
     * @param ray      The ray view to update.
     * @param selected Whether the ray should show the selected look.
     * @returns void — mutates the ray's drawable/scale/elevation.
     */
    private void _setRaySelected(View ray, boolean selected) {          // toggles a ray's selected visual state
        if (ray.getBackground() instanceof GradientDrawable) {           // ray has the expected drawable type
            GradientDrawable g = (GradientDrawable) ray.getBackground().mutate(); // mutate to avoid affecting shared state
            g.setStroke(selected ? (int) (2 * dp) : 0, selected ? 0xFFFFFFFF : Color.TRANSPARENT); // white ring if selected, none otherwise
        }
        ray.animate().cancel();                                          // cancel any in-flight scale animation
        ray.animate()
                .scaleX(selected ? 1.18f : 1f)                           // scale up if selected, back to normal otherwise
                .scaleY(selected ? 1.18f : 1f)
                .setDuration(140)                                         // over 140ms
                .start();                                                  // begin the animation
        ray.setElevation(selected ? 4 * dp : 0f);                        // lift selected ray above the others
    }

    /* ============================================================
     *  Effects
     * ============================================================ */

    /**
     * Plays a scale-bounce (1-&gt;1.08-&gt;1) on the centre disc for pick
     * feedback.
     *
     * @returns void — starts an animation as a side effect.
     */
    private void _pulseCentre() {                                        // scale-bounce feedback on the centre disc
        View disc = (View) centreLabel.getParent();                      // the disc container (centreLabel's parent)
        if (disc == null) return;                                        // nothing to animate if unattached
        disc.animate().cancel();                                         // cancel any in-flight animation
        disc.setScaleX(1f);                                              // reset scale before bouncing
        disc.setScaleY(1f);                                              // reset scale before bouncing
        disc.animate()
                .scaleX(1.08f).scaleY(1.08f)                             // scale up briefly
                .setDuration(120)                                         // over 120ms
                .withEndAction(() -> disc.animate()                      // then scale back down
                        .scaleX(1f).scaleY(1f)
                        .setDuration(150)
                        .start())
                .start();                                                  // begin the scale-up phase
    }

    /**
     * Cross-fades the panel background (fill + stroke) from prev to next
     * theme colours. Colours resolve via absolute-hue rotate(), so this is
     * independent of whichever theme SettingsManager sets from the
     * callback.
     *
     * @param prev Theme active before the pick.
     * @param next Theme just selected.
     * @returns void — animates {@code panelBg} in place.
     */
    private void _animatePopupBg(ThemeManager.Theme prev, ThemeManager.Theme next) { // cross-fades panel bg between themes
        if (panelBg == null) return;                                     // nothing to animate before show() runs

        int oldFill   = ThemeManager.rotate(ctx, R.color.skbar_whole_settings, prev.hueB); // previous theme's fill color
        int newFill   = ThemeManager.rotate(ctx, R.color.skbar_whole_settings, next.hueB); // new theme's fill color
        int oldStroke = ThemeManager.rotate(ctx, R.color.stroke_line_color,    prev.hueB); // previous theme's border color
        int newStroke = ThemeManager.rotate(ctx, R.color.stroke_line_color,    next.hueB); // new theme's border color

        if (prev == ThemeManager.Theme.AMBER) {   // AMBER = no rotation, pull raw
            oldFill   = ContextCompat.getColor(ctx, R.color.skbar_whole_settings); // use untouched original fill
            oldStroke = ContextCompat.getColor(ctx, R.color.stroke_line_color);   // use untouched original border
        }
        if (next == ThemeManager.Theme.AMBER) {                          // switching TO amber uses untouched originals too
            newFill   = ContextCompat.getColor(ctx, R.color.skbar_whole_settings); // use untouched original fill
            newStroke = ContextCompat.getColor(ctx, R.color.stroke_line_color);   // use untouched original border
        }

        final int fF = oldFill, tF = newFill, fS = oldStroke, tS = newStroke; // effectively-final copies for the lambda
        ArgbEvaluator argb = new ArgbEvaluator();                        // color interpolator
        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);              // drives the cross-fade progress
        anim.setDuration(350);                                            // over 350ms
        anim.addUpdateListener(a -> {                                    // on each animation frame
            float f = (float) a.getAnimatedValue();                      // current cross-fade progress, 0-1
            panelBg.setColor( (int) argb.evaluate(f, fF, tF));           // interpolate fill color
            panelBg.setStroke((int) (1 * dp), (int) argb.evaluate(f, fS, tS)); // interpolate stroke color
        });
        anim.start();                                                     // begin the cross-fade
    }

    /**
     * Dims the window behind the card, matching the other footer popups.
     *
     * @param p Popup whose host window should be dimmed.
     * @returns void — updates the popup's window layout params as a side effect.
     */
    private void _dimBehind(PopupWindow p) {                             // applies the FLAG_DIM_BEHIND window flag
        View container = p.getContentView().getRootView();               // popup's root view, holds the window layout params
        android.view.WindowManager wm =
                (android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE); // system window manager service
        android.view.WindowManager.LayoutParams lp =
                (android.view.WindowManager.LayoutParams) container.getLayoutParams(); // cast to window layout params
        lp.flags |= android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND; // enable dim-behind flag
        lp.dimAmount = 0.45f;                                             // set dim strength
        wm.updateViewLayout(container, lp);                               // apply updated layout params
    }

    /**
     * Dismisses the popup if it is currently showing.
     *
     * @returns void — hides the popup as a side effect.
     */
    public void dismiss() {                                              // hides the popup if shown
        if (popup != null && popup.isShowing()) popup.dismiss();        // only dismiss an actually-showing popup
    }
}

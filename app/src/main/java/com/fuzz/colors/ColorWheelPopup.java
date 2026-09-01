package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.animation.ValueAnimator;                               // drives the SPIN random-angle animation
import android.app.Activity;                                          // used to check finishing/destroyed state before showing
import android.content.Context;                                       // Android context for resources/services
import android.graphics.Canvas;                                       // canvas the wheel is painted onto
import android.graphics.Color;                                        // HSV<->RGB color conversion helpers
import android.graphics.Paint;                                        // paint objects for every drawn element
import android.graphics.Path;                                         // paths for the split-circle SPIN/SET halves
import android.graphics.RectF;                                        // bounds rect for the split-circle arcs
import android.graphics.SweepGradient;                                // full-hue ring gradient shader
import android.graphics.drawable.ColorDrawable;                       // transparent PopupWindow background
import android.view.Gravity;                                          // popup placement flag
import android.view.MotionEvent;                                      // touch event handling
import android.view.View;                                             // generic view type (wheel, anchor, decor)
import android.view.ViewGroup;                                        // layout params type for the wheel view
import android.view.WindowManager;                                    // BadTokenException handling
import android.view.animation.DecelerateInterpolator;                 // easing for the SPIN animation
import android.widget.PopupWindow;                                    // the popup window itself

import androidx.core.content.ContextCompat;                           // resolves color resources

/**
 * File:        ColorWheelPopup.java
 * Description: Press-and-hold popup: hue ring + 2 draggable markers + split
 *              centre circle (top half = SPIN, bottom half = SET). Outside
 *              tap closes silently.
 *
 *              Usage (see LEDManager._openRandColorWheel()):
 *                new ColorWheelPopup(Main).show(anchorButton, c1, c2,
 *                    (liveC1, liveC2)   -> { ... update button live ... },
 *                    (finalC1, finalC2) -> { ... SET pressed, send +
 *                    persist ... });
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class ColorWheelPopup {                                        // press-and-hold hue-ring dual-color picker popup

    public interface OnLiveChange { void onChange(int color1, int color2); } // callback fired continuously while dragging/spinning
    public interface OnClosed     { void onClosed(int color1, int color2); } // callback fired only when SET is tapped

    private static final int WHEEL_SIZE_DP = 190;                    // fixed wheel square size, dp
    private static final int OVERLAP_DP    = 22; // overlaps anchor corner
    private static final int RAISE_DP      = 25; // extra upward offset

    private final Context ctx;                                        // owning context, used for resources/theming/services
    private PopupWindow popup;                                        // the currently shown popup instance, if any
    private WheelView   wheelView;                                    // the custom wheel view inside the popup

    /**
     * Creates the popup helper bound to a context.
     *
     * @param ctx Android context used for resources, theming, and services.
     */
    public ColorWheelPopup(Context ctx) { this.ctx = ctx; }            // stores the owning context

    /**
     * Builds and shows the hue-ring popup at the anchor's top-right corner.
     *
     * @param anchor The random button - wheel pops up at its top-right corner.
     * @param color1 Initial left colour.
     * @param color2 Initial right colour.
     * @param live   Fired continuously while dragging a marker or spinning.
     * @param closed Fired only when SET is tapped; outside tap closes silently.
     * @returns void — displays the popup as a side effect.
     */
    public void show(View anchor, int color1, int color2, OnLiveChange live, OnClosed closed) { // builds and displays the hue-ring popup
        // Long-press posts this ~500ms out; if the anchor's activity finished
        // (or the view detached) while the finger was still down, its window
        // token is dead and showAtLocation() throws BadTokenException.
        if (anchor.getWindowToken() == null) {                         // anchor is detached, can't show safely
            android.util.Log.w("ColorWheelPopup", "show() bailed: anchor.getWindowToken() == null"); // log the bail reason
            return;                                                      // abort, nothing to attach to
        }
        if (ctx instanceof Activity) {                                  // context is an Activity, can check lifecycle state
            Activity act = (Activity) ctx;                              // cast for lifecycle checks
            if (act.isFinishing() || act.isDestroyed()) {                // activity is going away
                android.util.Log.w("ColorWheelPopup", "show() bailed: activity isFinishing=" + act.isFinishing() + " isDestroyed=" + act.isDestroyed()); // log the bail reason
                return;                                                   // abort, don't show
            }
        }

        float dp      = ctx.getResources().getDisplayMetrics().density; // density for dp-to-px conversions
        int   sizePx  = (int) (WHEEL_SIZE_DP * dp);                     // wheel square size in px
        int   overlap = (int) (OVERLAP_DP    * dp);                     // corner overlap offset in px
        int   raise   = (int) (RAISE_DP      * dp);                     // extra upward offset in px

        wheelView = new WheelView(ctx, color1, color2, live, () -> {    // build the wheel view, dismiss on SET commit
            if (popup != null) popup.dismiss(); // committed=true set before this
        });
        wheelView.setLayoutParams(new ViewGroup.LayoutParams(sizePx, sizePx)); // fixed square size

        popup = new PopupWindow(wheelView, sizePx, sizePx, true);       // build focusable popup around the wheel view
        popup.setOutsideTouchable(true);                                 // tapping outside dismisses the popup
        popup.setFocusable(true);                                        // popup can receive focus/back-press
        popup.setBackgroundDrawable(new ColorDrawable(0));                // transparent popup background (wheel draws its own)
        popup.setOnDismissListener(() -> {                                // fires when the popup closes, for any reason
            if (closed != null && wheelView.isCommitted())               // only report a result if SET was actually tapped
                closed.onClosed(wheelView.getColor1(), wheelView.getColor2()); // report the final committed colors
        });

        int[] loc = new int[2];                                          // scratch array for anchor's screen location
        anchor.getLocationOnScreen(loc);                                  // read anchor's on-screen position
        int x = loc[0] + anchor.getWidth() - overlap;                    // position wheel overlapping the anchor's right edge
        int y = loc[1] - sizePx + overlap - raise;                       // position wheel above the anchor, raised further up

        // showAtLocation() only ever uses its View argument for one thing:
        // parent.getWindowToken(), to know which window to attach the new
        // popup to. anchor (the RANDOM button) lives inside the already-open
        // "Dual Color" PopupWindow, not the Activity's own window - and
        // Android's WindowManager rejects TYPE_APPLICATION_PANEL windows
        // token-parented to another PopupWindow's window with
        // BadTokenException, every single time, not just on the rare
        // "activity finished mid long-press" race the two guards above
        // actually cover. That's the real bug: this was never about timing.
        // Fix: supply the Activity's own decor view as the token source
        // instead (always a valid top-level window), while still using
        // anchor's on-screen position for x/y so the wheel still appears
        // right at the button.
        View tokenSource = anchor;                                        // default token source, may be replaced below
        if (ctx instanceof Activity) {                                    // context is an Activity, has a decor view
            View decor = ((Activity) ctx).getWindow().getDecorView();     // the Activity's own top-level window view
            if (decor.getWindowToken() != null) tokenSource = decor;      // prefer the decor view's valid window token
        }

        try {
            popup.showAtLocation(tokenSource, Gravity.NO_GRAVITY, x, y);  // show at the computed absolute position
        } catch (WindowManager.BadTokenException e) {
            // Activity finished in the gap between the checks above and this
            // call - nothing to attach to anymore, safe to just drop it.
            android.util.Log.w("ColorWheelPopup", "show() bailed: BadTokenException from showAtLocation", e); // log and drop silently
        }
    }

    /**
     * Dismisses the popup if it is currently showing.
     *
     * @returns void — hides the popup as a side effect.
     */
    public void dismiss() {                                             // hides the popup if shown
        if (popup != null && popup.isShowing()) popup.dismiss();        // only dismiss an actually-showing popup
    }

    // ================================================================
    //  Wheel view — ring + markers + split-circle (top=SPIN, bot=SET)
    // ================================================================
    private static class WheelView extends View {                      // custom-drawn hue ring with dual markers and SPIN/SET

        private final float[] hsv1 = {40f,  0.85f, 0.9f};              // left marker's HSV, hue driven by drag/spin
        private final float[] hsv2 = {220f, 0.85f, 0.9f};              // right marker's HSV, hue driven by drag/spin
        private final OnLiveChange live;                                // callback fired on every live color change
        private final Runnable     onSet;                               // callback fired when SET is committed

        private final Paint ringPaint    = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the full-hue sweep ring
        private final Paint holePaint    = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the center hole background
        private final Paint spinPaint    = new Paint(Paint.ANTI_ALIAS_FLAG); // top half
        private final Paint setPaint     = new Paint(Paint.ANTI_ALIAS_FLAG); // bottom half
        private final Paint dividerPaint = new Paint(Paint.ANTI_ALIAS_FLAG); // divider line
        private final Paint spinTxtPaint = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the "SPIN" label
        private final Paint setTxtPaint  = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the "SET" label
        private final Paint markerFill   = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for each marker's fill
        private final Paint markerBorder = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for each marker's border

        private float cx, cy, radius, markerRadius, holeRadius, spinRadius; // wheel geometry, computed in onSizeChanged

        private int     draggingMarker  = 0;                            // 0 = none, 1 = dragging hsv1, 2 = dragging hsv2
        private boolean spinDownValid   = false;                        // true if ACTION_DOWN landed validly in the SPIN half
        private boolean setDownValid    = false;                        // true if ACTION_DOWN landed validly in the SET half
        private boolean committed       = false; // true only when SET tapped

        private ValueAnimator spinAnim;                                  // drives the SPIN random-angle animation

        /**
         * Creates the wheel view seeded with two initial colors.
         *
         * @param ctx    Android context.
         * @param color1 Initial left color.
         * @param color2 Initial right color.
         * @param live   Callback fired on every live color change.
         * @param onSet  Callback fired when SET is committed.
         */
        WheelView(Context ctx, int color1, int color2, OnLiveChange live, Runnable onSet) { // builds paints and seeds initial hues
            super(ctx);                                                   // call base View constructor
            this.live  = live;                                            // store live-change callback
            this.onSet = onSet;                                           // store SET-commit callback

            float[] tmp = new float[3];                                  // scratch HSV triplet for extraction
            Color.colorToHSV(color1, tmp); hsv1[0] = tmp[0];              // extract and seed left marker's hue
            Color.colorToHSV(color2, tmp); hsv2[0] = tmp[0];              // extract and seed right marker's hue

            holePaint.setColor(ThemeManager.getColor(ctx, R.color.skbar_whole_settings)); // theme-resolved center hole color
            spinPaint.setColor(ThemeManager.getColor(ctx, R.color.skbar_settings_title)); // copper — SPIN top, theme-aware
            setPaint.setColor(ContextCompat.getColor(ctx, R.color.wheel_set_color));        // green — SET bottom
            dividerPaint.setColor(ContextCompat.getColor(ctx, R.color.wheel_divider_color)); // divider line color
            dividerPaint.setStrokeWidth(2f);                              // fixed divider line width

            spinTxtPaint.setColor(ContextCompat.getColor(ctx, R.color.wheel_label_text)); // SPIN label text color
            spinTxtPaint.setTextAlign(Paint.Align.CENTER);                 // center SPIN label text
            spinTxtPaint.setFakeBoldText(true);                            // bold SPIN label

            setTxtPaint.setColor(ContextCompat.getColor(ctx, R.color.wheel_label_text)); // SET label text color
            setTxtPaint.setTextAlign(Paint.Align.CENTER);                  // center SET label text
            setTxtPaint.setFakeBoldText(true);                             // bold SET label

            markerFill.setStyle(Paint.Style.FILL);                        // marker fill is a solid fill
            markerBorder.setStyle(Paint.Style.FILL);                      // marker border drawn as a larger filled circle underneath
            markerBorder.setColor(ContextCompat.getColor(ctx, R.color.wheel_divider_color)); // marker border color
        }

        /**
         * Returns the left marker's current color.
         *
         * @returns The left marker's RGB color, computed from its HSV state.
         */
        int     getColor1()   { return Color.HSVToColor(hsv1); }        // converts left marker's HSV to RGB

        /**
         * Returns the right marker's current color.
         *
         * @returns The right marker's RGB color, computed from its HSV state.
         */
        int     getColor2()   { return Color.HSVToColor(hsv2); }        // converts right marker's HSV to RGB

        /**
         * Reports whether SET was tapped (vs. dismissed by an outside tap).
         *
         * @returns True only if SET was tapped.
         */
        boolean isCommitted() { return committed; }                     // exposes the committed flag

        /**
         * Recomputes wheel geometry and rebuilds the hue-ring gradient when
         * the view's size changes.
         *
         * @param w    New view width, px.
         * @param h    New view height, px.
         * @param oldw Previous view width, px.
         * @param oldh Previous view height, px.
         * @returns void — updates layout fields and the ring shader.
         */
        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) { // View lifecycle: recompute geometry on size change
            super.onSizeChanged(w, h, oldw, oldh);                       // run base View sizing first
            cx = w / 2f;                                                  // wheel center x
            cy = h / 2f;                                                  // wheel center y
            radius       = Math.min(w, h) / 2f - 4f;                      // outer ring radius, inset slightly
            holeRadius   = radius * 0.62f;                                // inner hole radius (ring thickness = radius - holeRadius)
            spinRadius   = holeRadius * 0.85f;                            // split-circle (SPIN/SET) radius
            markerRadius = radius * 0.105f;                               // draggable marker radius

            int[] colors = new int[37];                                  // 37 sample colors around the full hue range
            for (int i = 0; i <= 36; i++)                                 // walk every 10-degree hue step
                colors[i] = Color.HSVToColor(new float[]{i * 10f, 0.85f, 0.95f}); // sample color at this hue step
            ringPaint.setShader(new SweepGradient(cx, cy, colors, null)); // build the full-hue sweep gradient

            float txtSize = spinRadius * 0.42f;                          // label text size, proportional to split-circle radius
            spinTxtPaint.setTextSize(txtSize);                            // apply to SPIN label
            setTxtPaint.setTextSize(txtSize);                             // apply to SET label
        }

        /**
         * Draws the hue ring, center hole, split SPIN/SET circle with
         * divider and labels, and both draggable markers.
         *
         * @param canvas Canvas to draw onto.
         * @returns void — paints directly to the canvas.
         */
        @Override
        protected void onDraw(Canvas canvas) {                          // View draw callback
            // ring + hole base
            canvas.drawCircle(cx, cy, radius, ringPaint);                 // draw the full-hue sweep ring
            canvas.drawCircle(cx, cy, holeRadius, holePaint);             // draw the center hole, covering the ring's inner area

            // split centre circle — clip top/bottom halves
            RectF bounds = new RectF(cx - spinRadius, cy - spinRadius,
                                     cx + spinRadius, cy + spinRadius);   // bounding box for the split-circle arcs

            // top half — SPIN
            Path topHalf = new Path();                                   // path for the top (SPIN) half
            topHalf.addArc(bounds, 180f, 180f); // 180→360 = top arc
            topHalf.lineTo(cx, cy);                                       // close back to center
            topHalf.close();                                              // seal the path
            canvas.drawPath(topHalf, spinPaint);                          // draw the SPIN half

            // bottom half — SET
            Path botHalf = new Path();                                   // path for the bottom (SET) half
            botHalf.addArc(bounds, 0f, 180f);   // 0→180 = bottom arc
            botHalf.lineTo(cx, cy);                                       // close back to center
            botHalf.close();                                              // seal the path
            canvas.drawPath(botHalf, setPaint);                           // draw the SET half

            // divider line across the middle
            canvas.drawLine(cx - spinRadius, cy, cx + spinRadius, cy, dividerPaint); // draw the horizontal divider

            // labels — SPIN centred in top half, SET in bottom half
            float q = spinRadius * 0.38f; // quarter offset from centre
            canvas.drawText("SPIN", cx, cy - q + spinTxtPaint.getTextSize() * 0.35f, spinTxtPaint); // draw SPIN label
            canvas.drawText("SET",  cx, cy + q + setTxtPaint.getTextSize()  * 0.35f, setTxtPaint);  // draw SET label

            drawMarker(canvas, hsv1[0]);                                  // draw the left marker at its current hue
            drawMarker(canvas, hsv2[0]);                                  // draw the right marker at its current hue
        }

        /**
         * Draws one hue marker on the ring.
         *
         * @param canvas   Canvas to draw onto.
         * @param angleDeg The marker's hue angle, degrees.
         * @returns void — paints directly to the canvas.
         */
        private void drawMarker(Canvas canvas, float angleDeg) {        // draws one hue marker on the ring
            float[] p = markerPos(angleDeg);                             // compute this marker's screen position
            markerFill.setColor(Color.HSVToColor(new float[]{angleDeg, 0.85f, 0.9f})); // recolor fill to this hue's color
            canvas.drawCircle(p[0], p[1], markerRadius + 3f, markerBorder); // draw slightly larger border circle underneath
            canvas.drawCircle(p[0], p[1], markerRadius, markerFill);       // draw the colored fill circle on top
        }

        /**
         * Computes a marker's screen position from its hue angle.
         *
         * @param angleDeg The marker's hue angle, degrees.
         * @returns A two-element {x, y} array with the marker's screen position.
         */
        private float[] markerPos(float angleDeg) {                     // computes marker screen position from angle
            double rad = Math.toRadians(angleDeg);                       // convert hue angle to radians
            float  mr  = (radius + holeRadius) / 2f;                     // marker orbit radius, midway between ring bounds
            return new float[]{
                cx + (float) (Math.cos(rad) * mr),                       // marker x on the orbit circle
                cy + (float) (Math.sin(rad) * mr)};                      // marker y on the orbit circle
        }

        /**
         * Handles marker drag and SPIN/SET taps.
         *
         * @param event The touch event to handle.
         * @returns True if the event was consumed.
         */
        @Override
        public boolean onTouchEvent(MotionEvent event) {                // View touch callback
            float x = event.getX(), y = event.getY();                   // touch position, view-local coordinates
            float distCenter = (float) Math.hypot(x - cx, y - cy);      // distance from touch to wheel center

            switch (event.getActionMasked()) {                          // dispatch on touch action type
                case MotionEvent.ACTION_DOWN: {                          // finger/pointer just went down
                    float d1  = distToMarker(x, y, hsv1[0]);              // distance from touch to left marker
                    float d2  = distToMarker(x, y, hsv2[0]);              // distance from touch to right marker
                    float hit = markerRadius * 2.2f;                      // generous hit-test radius around each marker

                    if (distCenter <= spinRadius) {                       // touch landed inside the split circle
                        if (y < cy) spinDownValid = true; // top half → SPIN
                        else        setDownValid  = true; // bottom half → SET
                    } else if (d1 <= hit && d1 <= d2) {                   // touch is closest to (and within range of) marker 1
                        draggingMarker = 1;                                // start dragging the left marker
                    } else if (d2 <= hit) {                                // touch is within range of marker 2
                        draggingMarker = 2;                                // start dragging the right marker
                    }
                    return true;                                          // consume the event
                }
                case MotionEvent.ACTION_MOVE: {                           // finger/pointer moved
                    if (draggingMarker != 0) {                            // a marker drag is in progress
                        float angle = norm((float) Math.toDegrees(Math.atan2(y - cy, x - cx))); // compute normalized angle at touch position
                        if (draggingMarker == 1) hsv1[0] = angle; else hsv2[0] = angle; // update the dragged marker's hue
                        invalidate();                                      // request redraw with the new hue
                        notifyLive();                                      // notify caller of the live color change
                    }
                    return true;                                          // consume the event
                }
                case MotionEvent.ACTION_UP: {                             // finger/pointer lifted
                    if (spinDownValid && distCenter <= spinRadius && y < cy) { // release still inside SPIN half
                        spin();                                            // trigger the random spin animation
                    } else if (setDownValid && distCenter <= spinRadius && y >= cy) { // release still inside SET half
                        committed = true;                                  // mark this session as committed
                        if (onSet != null) onSet.run();                    // fire the SET-commit callback
                    }
                    spinDownValid  = false;                                // reset SPIN down-tracking
                    setDownValid   = false;                                // reset SET down-tracking
                    draggingMarker = 0;                                   // stop any marker drag
                    return true;                                          // consume the event
                }
            }
            return super.onTouchEvent(event);                            // fall back to default handling for other actions
        }

        /**
         * Computes the distance from a point to a marker's current
         * position.
         *
         * @param x        Touch x position.
         * @param y        Touch y position.
         * @param angleDeg The marker's hue angle, degrees.
         * @returns The distance from ({@code x}, {@code y}) to the marker.
         */
        private float distToMarker(float x, float y, float angleDeg) {  // distance from touch to a marker
            float[] p = markerPos(angleDeg);                             // marker's current screen position
            return (float) Math.hypot(x - p[0], y - p[1]);              // Euclidean distance
        }

        /**
         * Normalizes an angle into the [0, 360) range.
         *
         * @param deg Angle in degrees, any range.
         * @returns The equivalent angle in [0, 360).
         */
        private float norm(float deg) {                                 // normalizes angle into [0,360)
            float m = deg % 360f;                                        // remainder, may be negative
            return m < 0 ? m + 360f : m;                                 // wrap negative remainders into [0,360)
        }

        /**
         * Animates a random spin of both hue markers.
         *
         * @returns void — starts an animation as a side effect.
         */
        private void spin() {                                            // animates a random spin of both hue markers
            if (spinAnim != null) spinAnim.cancel();                     // cancel any in-flight spin animation
            final float startA1  = hsv1[0], startA2  = hsv2[0];         // starting hues for both markers
            final float targetA1 = (float) (Math.random() * 360) + 720f; // random target for marker 1, plus extra full turns
            final float targetA2 = (float) (Math.random() * 360) + 720f; // random target for marker 2, plus extra full turns

            spinAnim = ValueAnimator.ofFloat(0f, 1f);                    // drives the spin progress from 0 to 1
            spinAnim.setDuration(800);                                    // over 800ms
            spinAnim.setInterpolator(new DecelerateInterpolator(1.6f));  // decelerating easing for a natural spin-down
            spinAnim.addUpdateListener(a -> {                             // on each animation frame
                float t = (float) a.getAnimatedValue();                   // current spin progress, 0-1
                hsv1[0] = norm(startA1 + t * (targetA1 - startA1));       // interpolate and normalize marker 1's hue
                hsv2[0] = norm(startA2 + t * (targetA2 - startA2));       // interpolate and normalize marker 2's hue
                invalidate();                                              // request redraw with the new hues
                notifyLive();                                              // notify caller of the live color change
            });
            spinAnim.start();                                              // begin the spin animation
        }

        /**
         * Fires the live-change callback with the current colors.
         *
         * @returns void — invokes the {@code live} callback as a side effect.
         */
        private void notifyLive() {                                      // fires the live-change callback with current colors
            if (live != null) live.onChange(getColor1(), getColor2());   // notify caller with both current colors
        }
    }
}

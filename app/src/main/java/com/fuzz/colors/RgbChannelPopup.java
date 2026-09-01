package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        RgbChannelPopup.java
 * Description: Press-to-open horizontal slider popup for a single RGB
 *              channel (R, G or B). Always anchored to the RGB row itself
 *              (_rgbS) so it opens in the same fixed spot above the row
 *              regardless of which of the three fields was tapped. Drag/tap
 *              live-updates the 0-255 value on a glass-card slider with a
 *              soft drop shadow, gradient track and a breathing-pulse
 *              thumb, plus a live mixed-colour preview swatch. It NEVER
 *              sends anything over UDP - it only reports the value back to
 *              the caller so it can be written into the pending custom-RGB
 *              fields; the physical SEND button (_btn_sendcolor) still owns
 *              the actual DATAs.sendColor() call.
 *
 *              Usage (see LEDManager._setupRgbInputs()):
 *                new RgbChannelPopup(Main).show(LED_ROW_RgbInputs, _R,
 *                    currentRgb, value ->
 *                    LED_EDIT_CustomRGB[_R].setText(String.valueOf(value)));
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.animation.ArgbEvaluator;                               // interpolates thumb color between dark/full accent
import android.animation.ValueAnimator;                               // drives press-bounce and breathing-glow animations
import android.app.Activity;                                          // used to check finishing/destroyed state before showing
import android.content.Context;                                       // Android context for resources/services
import android.graphics.Canvas;                                       // canvas the slider card is painted onto
import android.graphics.Color;                                        // color math (HSV conversion, alpha extraction)
import android.graphics.LinearGradient;                                // gradient shaders for panel background and fill track
import android.graphics.Paint;                                        // paint objects for every drawn element
import android.graphics.Shader;                                       // tile mode constant for gradients
import android.graphics.drawable.ColorDrawable;                       // transparent PopupWindow background
import android.view.Gravity;                                          // popup placement flag
import android.view.HapticFeedbackConstants;                          // haptic feedback on drag start
import android.view.MotionEvent;                                      // touch event handling
import android.view.View;                                             // base class for the custom slider view
import android.view.ViewGroup;                                        // layout params type for the slider view
import android.view.WindowManager;                                    // BadTokenException handling
import android.view.animation.OvershootInterpolator;                  // bounce interpolator for pop-in/press animations
import android.widget.PopupWindow;                                    // the popup window itself

import androidx.core.content.ContextCompat;                           // resolves color resources

public class RgbChannelPopup {                                        // press-to-open slider popup for one RGB channel

    public interface OnLiveChange { void onChange(int value); }        // callback fired continuously while dragging

    // Visible card size - the popup itself is larger to leave bleed room for
    // the drawn drop shadow (see MARGIN_DP), so the card doesn't get clipped.
    private static final int CARD_WIDTH_DP  = 236;                    // visible card width, dp
    private static final int CARD_HEIGHT_DP = 100;                    // visible card height, dp
    private static final int MARGIN_DP      = 12;                     // shadow bleed on every side, dp
    private static final int SHADOW_DROP_DP = 6;                      // extra bleed below (drop direction), dp
    private static final int RAISE_DP       = 10;                     // gap kept between card and anchor, dp
    private static final int SCREEN_MARGIN_DP = 8;                    // min gap to screen edges, dp

    private final Context ctx;                                        // owning context, used for resources/theming/services
    private PopupWindow popup;                                        // the currently shown popup instance, if any
    private SliderView  sliderView;                                   // the custom slider view inside the popup

    /**
     * Creates the popup helper bound to a context.
     *
     * @param ctx Android context used for resources, theming, and services.
     */
    public RgbChannelPopup(Context ctx) { this.ctx = ctx; }            // stores the owning context

    /**
     * Builds and shows the slider popup anchored above the RGB row.
     *
     * @param anchor     Fixed anchor (the RGB row container) - same spot for R/G/B.
     * @param channel    LEDManager._R / _G / _B (0/1/2).
     * @param currentRgb Snapshot {r,g,b} of the pending custom colour at open time.
     * @param live       Fired continuously while dragging - value only, never sends.
     * @returns void — displays the popup as a side effect.
     */
    public void show(View anchor, int channel, int[] currentRgb, OnLiveChange live) { // builds and displays the channel slider popup
        // Guards against WindowManager.BadTokenException if the anchor's
        // activity finished (or the view detached) before this ran - see
        // ColorWheelPopup.show() for the full explanation.
        if (anchor.getWindowToken() == null) return;                   // anchor is detached, can't show safely
        if (ctx instanceof Activity) {                                  // context is an Activity, can check lifecycle state
            Activity act = (Activity) ctx;                              // cast for lifecycle checks
            if (act.isFinishing() || act.isDestroyed()) return;         // activity is going away, don't show
        }

        float dp      = ctx.getResources().getDisplayMetrics().density; // density for dp-to-px conversions
        int   wPx     = (int) ((CARD_WIDTH_DP  + 2 * MARGIN_DP) * dp);  // popup width including shadow bleed
        int   hPx     = (int) ((CARD_HEIGHT_DP + 2 * MARGIN_DP + SHADOW_DROP_DP) * dp); // popup height including shadow bleed
        int   marginPx = (int) (MARGIN_DP * dp);                        // shadow margin in px
        int   rise     = (int) (RAISE_DP  * dp);                        // gap above the anchor in px
        int   screenMargin = (int) (SCREEN_MARGIN_DP * dp);             // min screen-edge gap in px
        int   screenW  = ctx.getResources().getDisplayMetrics().widthPixels; // screen width for horizontal clamping

        sliderView = new SliderView(ctx, channel, currentRgb, live);    // build the custom slider view
        sliderView.setLayoutParams(new ViewGroup.LayoutParams(wPx, hPx)); // size it to the computed popup dimensions

        popup = new PopupWindow(sliderView, wPx, hPx, true);            // build focusable popup around the slider view
        popup.setOutsideTouchable(true);                                 // tapping outside dismisses the popup
        popup.setFocusable(true);                                        // popup can receive focus/back-press
        popup.setBackgroundDrawable(new ColorDrawable(0));               // transparent popup background (card draws its own)

        int[] loc = new int[2];                                         // scratch array for anchor's screen location
        anchor.getLocationOnScreen(loc);                                 // read anchor's on-screen position
        int x = loc[0] + anchor.getWidth() / 2 - wPx / 2;                // center popup horizontally over anchor
        x = Math.max(screenMargin, Math.min(x, screenW - wPx - screenMargin)); // clamp within screen margins
        int y = loc[1] - (hPx - marginPx) - rise;                        // position popup above the anchor with a raise gap

        try {
            popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);      // show at the computed absolute position
        } catch (WindowManager.BadTokenException e) {
            return; // activity finished in the gap between the checks above and here
        }

        // Pop-in: scale up from the anchor edge + fade, with a light overshoot bounce.
        sliderView.setAlpha(0f);                                         // start fully transparent
        sliderView.setScaleX(0.82f);                                     // start slightly shrunk horizontally
        sliderView.setScaleY(0.82f);                                     // start slightly shrunk vertically
        sliderView.setPivotX(loc[0] + anchor.getWidth() / 2f - x);       // pivot horizontally at the anchor's center
        sliderView.setPivotY(hPx - marginPx * 0.6f);                     // pivot near the bottom (anchor edge)
        sliderView.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)                         // animate to full size/opacity
                .setDuration(220)                                         // over 220ms
                .setInterpolator(new OvershootInterpolator(1.7f))        // with a light overshoot bounce
                .start();                                                 // begin the animation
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
    //  Slider view - soft shadow, gradient glass card, slim track
    // ================================================================
    private static class SliderView extends View {                     // custom-drawn glass-card RGB channel slider

        private final int   channel;                                    // which channel this slider controls (0=R, 1=G, 2=B)
        private final int[] rgb;                                        // live mixed colour; [channel] tracks this slider
        private final int   accentColor;                                // channel's pure accent color (red/green/blue)
        private final int   darkAccent;                                 // darkened version of accentColor for low values
        private final OnLiveChange live;                                // callback fired on every value change
        private final float dp;                                        // display density for px conversions

        private final Paint shadowPaint   = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the layered drop shadow
        private final Paint panelPaint    = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the glass card background gradient
        private final Paint panelStroke   = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the card's thin border
        private final Paint badgeFill     = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the channel-letter badge fill
        private final Paint badgeStroke   = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the channel-letter badge ring
        private final Paint trackBgPaint  = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the slider track background
        private final Paint fillPaint     = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the slider track's filled gradient
        private final Paint glowPaint     = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the thumb's breathing glow
        private final Paint thumbPaint    = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the thumb fill
        private final Paint thumbBorder   = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the thumb's white border
        private final Paint labelPaint    = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the channel letter label
        private final Paint valuePaint    = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the numeric value readout
        private final Paint swatchPaint   = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the mixed-colour preview swatch fill
        private final Paint swatchBorder  = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the preview swatch border

        private float value;                                            // current channel value, 0-255, float for smooth drag

        // Card rect (inset from the full view by the shadow margin).
        private float cardLeft, cardTop, cardRight, cardBottom, panelCorner; // card bounds and corner radius, computed in onSizeChanged

        private float badgeCx, badgeCy, badgeRadius;                    // channel-letter badge geometry
        private float swatchCx, swatchCy, swatchRadius;                 // preview swatch geometry
        private float valueCx, valueBaseline;                           // numeric value readout position
        private float trackLeft, trackRight, trackY, trackRadius;       // slider track geometry
        private float thumbRadius;                                      // thumb circle radius
        private float sliderZoneTop;                                    // generous tap band start (y), touches below this count as drag

        private boolean dragging   = false;                             // true while a drag gesture is active
        private float   thumbScale = 1f;                                // animated press-bounce scale for the thumb
        private float   breathT    = 0f;                                // animated ambient glow phase, 0..1
        private ValueAnimator breathAnim;                                // drives the ambient breathing glow
        private ValueAnimator scaleAnim;                                 // drives the thumb press-bounce scale

        /**
         * Creates the slider view for one RGB channel.
         *
         * @param ctx          Android context.
         * @param channel      Which channel this slider controls (0=R, 1=G, 2=B).
         * @param rgbSnapshot  Snapshot {r,g,b} of the pending custom colour at open time.
         * @param live         Callback fired on every value change.
         */
        SliderView(Context ctx, int channel, int[] rgbSnapshot, OnLiveChange live) { // builds paints and initial state for this channel
            super(ctx);                                                  // call base View constructor
            this.channel = channel;                                     // store which channel this slider controls
            this.rgb     = new int[]{rgbSnapshot[0], rgbSnapshot[1], rgbSnapshot[2]}; // copy the initial mixed color
            this.live    = live;                                        // store live-change callback
            this.value   = clamp(rgb[channel]);                         // initialize slider value from the snapshot
            this.dp      = ctx.getResources().getDisplayMetrics().density; // store density for px conversions

            int colorRes = channel == 0 ? R.color.rgb_pure_red          // pick this channel's accent color resource
                         : channel == 1 ? R.color.rgb_pure_green
                                        : R.color.rgb_pure_blue;
            accentColor = ContextCompat.getColor(ctx, colorRes);        // resolve the accent color

            float[] hsv = new float[3];                                 // scratch HSV triplet
            Color.colorToHSV(accentColor, hsv);                         // decompose accent color into HSV
            hsv[2] = 0.24f;                                              // darken by lowering value (brightness)
            darkAccent = Color.HSVToColor(hsv);                          // recompose as the darkened accent

            panelStroke.setStyle(Paint.Style.STROKE);                    // card border is a stroke, not a fill
            panelStroke.setStrokeWidth(1.4f * dp);                       // thin border width
            panelStroke.setColor(accentColor);                           // border tinted with the channel accent
            panelStroke.setAlpha(75);                                    // subtle, low-opacity border

            badgeFill.setColor(accentColor);                             // badge fill uses accent color
            badgeFill.setAlpha(40);                                      // soft, low-opacity fill
            badgeStroke.setStyle(Paint.Style.STROKE);                    // badge ring is a stroke
            badgeStroke.setStrokeWidth(1.6f * dp);                       // badge ring width
            badgeStroke.setColor(accentColor);                           // badge ring tinted with accent

            trackBgPaint.setColor(ContextCompat.getColor(ctx, R.color.skbar_track_color)); // track background uses standard track color

            thumbBorder.setColor(Color.WHITE);                           // thumb border is white
            thumbBorder.setAlpha(235);                                   // near-opaque border

            labelPaint.setColor(accentColor);                            // channel letter uses accent color
            labelPaint.setTextAlign(Paint.Align.CENTER);                 // center the letter within the badge
            labelPaint.setFakeBoldText(true);                            // bold channel letter
            labelPaint.setShadowLayer(7f * dp, 0, 0, accentColor);       // soft glow behind the letter

            valuePaint.setColor(Color.WHITE);                            // numeric readout is white
            valuePaint.setTextAlign(Paint.Align.CENTER);                 // center the readout text
            valuePaint.setFakeBoldText(true);                            // bold readout text

            swatchBorder.setStyle(Paint.Style.STROKE);                   // preview swatch border is a stroke
            swatchBorder.setStrokeWidth(1.5f * dp);                      // swatch border width
            swatchBorder.setColor(ThemeManager.getColor(ctx, R.color.stroke_line_color)); // theme-resolved swatch border color

            setLayerType(LAYER_TYPE_SOFTWARE, null); // shadow layers need software rendering
            _startBreathing();                                          // start the ambient breathing glow animation
        }

        // ------------------------------------------------------------
        // Layout - card inset from the view by MARGIN_DP for shadow bleed
        // ------------------------------------------------------------
        /**
         * Recomputes all card/badge/track/thumb geometry when the view's
         * size changes, and rebuilds the gradient shaders that depend on it.
         *
         * @param w    New view width, px.
         * @param h    New view height, px.
         * @param oldw Previous view width, px.
         * @param oldh Previous view height, px.
         * @returns void — updates layout fields and paint shaders.
         */
        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) { // View lifecycle: recompute geometry on size change
            super.onSizeChanged(w, h, oldw, oldh);                       // run base View sizing first

            float margin = 12f * dp;                                    // shadow bleed margin, px
            cardLeft   = margin;                                         // card left edge, inset by margin
            cardTop    = margin;                                         // card top edge, inset by margin
            cardRight  = w - margin;                                     // card right edge, inset by margin
            cardBottom = h - margin - 6f * dp; // extra room for the downward shadow drop
            float cardW = cardRight - cardLeft;                          // computed card width
            float cardH = cardBottom - cardTop;                          // computed card height
            panelCorner = cardH * 0.26f;                                 // card corner radius, proportional to height

            float pad = cardW * 0.055f;                                  // inner padding, proportional to width

            badgeRadius = cardH * 0.185f;                                // channel badge radius
            badgeCx = cardLeft + pad + badgeRadius;                      // badge center x, left-aligned with padding
            badgeCy = cardTop + cardH * 0.30f;                           // badge center y
            labelPaint.setTextSize(badgeRadius * 1.15f);                 // scale letter size to badge radius

            swatchRadius = badgeRadius * 0.82f;                          // preview swatch radius, slightly smaller than badge
            swatchCx = cardRight - pad - swatchRadius;                   // swatch center x, right-aligned with padding
            swatchCy = badgeCy;                                          // swatch center y, level with badge

            valueCx = cardLeft + cardW / 2f;                             // numeric readout centered horizontally
            valuePaint.setTextSize(cardH * 0.30f);                       // scale readout text to card height
            valueBaseline = badgeCy + valuePaint.getTextSize() * 0.36f;  // readout baseline, level with badge row

            float trackHeight = cardH * 0.11f;                           // track thickness, proportional to card height
            trackY      = cardTop + cardH * 0.70f;                       // track vertical center
            trackRadius = trackHeight / 2f;                              // track corner radius (fully rounded ends)
            thumbRadius = cardH * 0.155f;                                // thumb circle radius
            float glowRadius = thumbRadius * 1.5f;                       // glow radius around the thumb
            float trackInset = Math.max(pad, glowRadius + 3f * dp);      // track inset, wide enough to fit the glow
            trackLeft  = cardLeft + trackInset;                          // track left edge
            trackRight = cardRight - trackInset;                         // track right edge

            sliderZoneTop = cardTop + cardH * 0.5f;                      // touches below this y count as drag gestures

            // Soft glass gradient - a touch lighter at the top, settling to the base tone.
            int baseBg = ThemeManager.getColor(getContext(), R.color.skbar_whole_settings); // theme-resolved base card color
            panelPaint.setShader(new LinearGradient(
                    0, cardTop, 0, cardBottom, _lighten(baseBg, 0.07f), baseBg, Shader.TileMode.CLAMP)); // top-lighter vertical gradient

            fillPaint.setShader(new LinearGradient(
                    trackLeft, 0, trackRight, 0, darkAccent, accentColor, Shader.TileMode.CLAMP)); // dark-to-accent horizontal gradient for the fill
        }

        /**
         * Lightens a color by raising its HSV value component.
         *
         * @param color The base color to lighten.
         * @param amt   Amount to raise the HSV value by, 0-1.
         * @returns The lightened color, alpha preserved.
         */
        private static int _lighten(int color, float amt) {             // raises a color's HSV brightness
            float[] hsv = new float[3];                                 // scratch HSV triplet
            Color.colorToHSV(color, hsv);                                // decompose color into HSV
            hsv[2] = Math.min(1f, hsv[2] + amt);                        // raise value component, clamped to 1
            return Color.HSVToColor(Color.alpha(color), hsv);           // recompose color, preserving original alpha
        }

        // ------------------------------------------------------------
        // Drawing
        // ------------------------------------------------------------
        /**
         * Draws the card shadow, glass panel, channel badge, value readout,
         * preview swatch, slider track, and thumb, in back-to-front order.
         *
         * @param canvas Canvas to draw onto.
         * @returns void — paints directly to the canvas.
         */
        @Override
        protected void onDraw(Canvas canvas) {                          // View draw callback
            _drawShadow(canvas);                                        // draw the layered drop shadow first (behind everything)

            canvas.drawRoundRect(cardLeft, cardTop, cardRight, cardBottom,
                    panelCorner, panelCorner, panelPaint);               // draw the glass card background
            canvas.drawRoundRect(cardLeft + 0.75f, cardTop + 0.75f, cardRight - 0.75f, cardBottom - 0.75f,
                    panelCorner, panelCorner, panelStroke);              // draw the card's thin border, slightly inset

            // Channel badge (soft ring chip).
            canvas.drawCircle(badgeCx, badgeCy, badgeRadius, badgeFill);  // draw badge fill circle
            canvas.drawCircle(badgeCx, badgeCy, badgeRadius, badgeStroke); // draw badge ring
            String label = channel == 0 ? "R" : channel == 1 ? "G" : "B"; // pick this channel's letter
            canvas.drawText(label, badgeCx, badgeCy + labelPaint.getTextSize() * 0.36f, labelPaint); // draw the channel letter, vertically centered

            // Live value readout, centred.
            canvas.drawText(String.valueOf((int) value), valueCx, valueBaseline, valuePaint); // draw the current integer value

            // Mixed-colour live preview swatch.
            swatchPaint.setColor(Color.rgb(rgb[0], rgb[1], rgb[2]));      // recolor swatch paint to the current mixed RGB
            canvas.drawCircle(swatchCx, swatchCy, swatchRadius, swatchPaint); // draw the swatch fill
            canvas.drawCircle(swatchCx, swatchCy, swatchRadius, swatchBorder); // draw the swatch border

            // Slim track background + gradient fill up to the thumb.
            canvas.drawRoundRect(trackLeft, trackY - trackRadius, trackRight, trackY + trackRadius,
                    trackRadius, trackRadius, trackBgPaint);             // draw full track background
            float thumbX = thumbX();                                     // compute current thumb x position
            canvas.save();                                                // save canvas state before clipping
            canvas.clipRect(trackLeft, trackY - trackRadius, thumbX, trackY + trackRadius); // clip to the filled portion up to the thumb
            canvas.drawRoundRect(trackLeft, trackY - trackRadius, trackRight, trackY + trackRadius,
                    trackRadius, trackRadius, fillPaint);                // draw the gradient fill (clipped to filled portion)
            canvas.restore();                                            // restore canvas state after clipping

            // Single soft breathing glow behind the thumb.
            glowPaint.setColor(accentColor);                             // glow uses the channel accent color
            glowPaint.setAlpha((int) (breathT * 70));                    // alpha driven by the breathing animation phase
            canvas.drawCircle(thumbX, trackY, thumbRadius * 1.5f * thumbScale, glowPaint); // draw the glow behind the thumb

            // Thumb, coloured by intensity (dark -> full accent as value rises).
            float t = value / 255f;                                     // normalize value to 0-1 for color interpolation
            int thumbColor = (int) new ArgbEvaluator().evaluate(t, darkAccent, accentColor); // interpolate thumb color by intensity
            thumbPaint.setColor(thumbColor);                             // apply interpolated thumb color
            canvas.drawCircle(thumbX, trackY, thumbRadius * thumbScale + 2.5f, thumbBorder); // draw thumb border (slightly larger)
            canvas.drawCircle(thumbX, trackY, thumbRadius * thumbScale, thumbPaint); // draw thumb fill on top
        }

        /**
         * Draws a layered, decreasing-alpha rounded-rect shadow bled into
         * the view's outer margin, behind the card.
         *
         * @param canvas Canvas to draw onto.
         * @returns void — paints directly to the canvas.
         */
        private void _drawShadow(Canvas canvas) {                       // layered soft drop shadow behind the card
            int layers = 5;                                              // number of shadow layers to blend
            for (int i = 0; i < layers; i++) {                           // walk each shadow layer, outer to inner
                float t = (layers - i) / (float) layers;      // 1f (outer) -> ~0.2f (inner)
                float spread = t * 10f * dp;                              // how far this layer bleeds outward
                float dy = t * 5f * dp;                        // shadow falls downward
                int alpha = (int) (10 + (1f - t) * 40);                  // inner layers are more opaque
                shadowPaint.setColor(Color.BLACK);                       // shadow color is black
                shadowPaint.setAlpha(alpha);                             // apply this layer's alpha
                canvas.drawRoundRect(
                        cardLeft - spread, cardTop - spread * 0.5f + dy,
                        cardRight + spread, cardBottom + spread * 0.5f + dy,
                        panelCorner + spread * 0.4f, panelCorner + spread * 0.4f, shadowPaint); // draw this shadow layer
            }
        }

        /**
         * Computes the thumb's current x position from the slider value.
         *
         * @returns The thumb's x coordinate along the track.
         */
        private float thumbX() {                                        // maps value to a track x position
            float p = value / 255f;                                     // normalize value to 0-1
            return trackLeft + p * (trackRight - trackLeft);            // interpolate across the track width
        }

        // ------------------------------------------------------------
        // Touch - tap-to-jump + drag, anywhere along the slider row
        // ------------------------------------------------------------
        /**
         * Handles tap-to-jump and drag gestures anywhere in the lower
         * slider zone of the card.
         *
         * @param event The touch event to handle.
         * @returns True if the event was consumed.
         */
        @Override
        public boolean onTouchEvent(MotionEvent event) {                // View touch callback
            switch (event.getActionMasked()) {                          // dispatch on touch action type
                case MotionEvent.ACTION_DOWN: {                          // finger/pointer just went down
                    if (event.getY() >= sliderZoneTop) {                  // only start a drag within the slider zone
                        dragging = true;                                  // enter drag state
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); // tactile feedback on drag start
                        _animateThumbScale(1.2f);                         // bounce the thumb slightly larger
                        _setValueFromX(event.getX());                    // jump value to the tapped x position
                    }
                    return true;                                          // consume the event
                }
                case MotionEvent.ACTION_MOVE: {                           // finger/pointer moved
                    if (dragging) _setValueFromX(event.getX());          // update value only while dragging
                    return true;                                          // consume the event
                }
                case MotionEvent.ACTION_UP:                               // finger/pointer lifted
                case MotionEvent.ACTION_CANCEL: {                         // gesture cancelled
                    if (dragging) {                                       // only react if a drag was active
                        dragging = false;                                 // leave drag state
                        _animateThumbScale(1f);                           // shrink thumb back to normal size
                        performClick();                                   // fire accessibility click event
                    }
                    return true;                                          // consume the event
                }
            }
            return super.onTouchEvent(event);                            // fall back to default handling for other actions
        }

        /**
         * Accessibility click hook, required alongside a custom
         * {@link #onTouchEvent}.
         *
         * @returns Always true.
         */
        @Override
        public boolean performClick() {                                 // accessibility click override
            super.performClick();                                       // run base accessibility handling
            return true;                                                 // report the click as handled
        }

        /**
         * Updates the slider value from a touch x position, clamped to the
         * track bounds, and notifies the live-change callback.
         *
         * @param x Touch x position, view-local coordinates.
         * @returns void — updates {@code value}/{@code rgb} and requests a redraw.
         */
        private void _setValueFromX(float x) {                          // maps a touch x position to a new value
            float clampedX = Math.max(trackLeft, Math.min(trackRight, x)); // clamp x within the track bounds
            value = 255f * (clampedX - trackLeft) / (trackRight - trackLeft); // convert clamped x to a 0-255 value
            rgb[channel] = (int) value;                                  // update this channel's entry in the mixed color
            invalidate();                                                // request redraw with the new value
            if (live != null) live.onChange((int) value);               // notify caller of the live value change
        }

        /**
         * Clamps an integer to the valid 0-255 channel range.
         *
         * @param v Value to clamp.
         * @returns {@code v} clamped to [0, 255].
         */
        private static float clamp(int v) { return Math.max(0, Math.min(255, v)); } // clamps to the 0-255 channel range

        // ------------------------------------------------------------
        // Micro-animations
        // ------------------------------------------------------------
        /**
         * Animates the thumb's press-bounce scale toward a target value.
         *
         * @param target Target scale factor to animate toward.
         * @returns void — starts/replaces the scale animator as a side effect.
         */
        private void _animateThumbScale(float target) {                 // animates thumb scale with an overshoot bounce
            if (scaleAnim != null) scaleAnim.cancel();                   // cancel any in-flight scale animation
            scaleAnim = ValueAnimator.ofFloat(thumbScale, target);       // animate from current scale to target
            scaleAnim.setDuration(150);                                  // over 150ms
            scaleAnim.setInterpolator(new OvershootInterpolator(2.5f));  // with an overshoot bounce
            scaleAnim.addUpdateListener(a -> {                           // on each animation frame
                thumbScale = (float) a.getAnimatedValue();                // update thumb scale
                invalidate();                                             // request redraw
            });
            scaleAnim.start();                                            // begin the animation
        }

        /**
         * Starts the infinite ambient breathing-glow animation behind the
         * thumb.
         *
         * @returns void — starts the breath animator as a side effect.
         */
        private void _startBreathing() {                                // starts the ambient glow breathing loop
            breathAnim = ValueAnimator.ofFloat(0.35f, 1f);               // animate glow alpha factor between 0.35 and 1
            breathAnim.setDuration(900);                                  // over 900ms per half-cycle
            breathAnim.setRepeatCount(ValueAnimator.INFINITE);            // repeat forever
            breathAnim.setRepeatMode(ValueAnimator.REVERSE);              // reverse direction each cycle (breathing effect)
            breathAnim.addUpdateListener(a -> {                          // on each animation frame
                breathT = (float) a.getAnimatedValue();                   // update breathing phase
                invalidate();                                             // request redraw
            });
            breathAnim.start();                                           // begin the animation
        }

        /**
         * Cancels running animators when the view is detached, avoiding
         * leaked animation callbacks.
         *
         * @returns void — cancels animators as a side effect.
         */
        @Override
        protected void onDetachedFromWindow() {                         // View lifecycle: cleanup on detach
            super.onDetachedFromWindow();                                // run base detach handling first
            if (breathAnim != null) breathAnim.cancel();                 // stop the breathing animation
            if (scaleAnim  != null) scaleAnim.cancel();                  // stop any in-flight scale animation
        }
    }
}

package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.graphics.Canvas;                                       // canvas the pill is painted onto
import android.graphics.ColorFilter;                                  // Drawable color filter override
import android.graphics.DashPathEffect;                               // dashed stroke effect for the marching border
import android.graphics.Paint;                                        // paint objects for fill/stroke drawing
import android.graphics.PixelFormat;                                  // opacity constant returned by getOpacity()
import android.graphics.Rect;                                         // integer bounds passed to onBoundsChange
import android.graphics.RectF;                                        // float bounds used for drawing
import android.graphics.drawable.Drawable;                            // base class this drawable extends

/**
 * File:        RunningStrokeDrawable.java
 * Description: Rounded-pill background for the "selected" nav button: a
 *              light tinted fill plus a dashed accent stroke whose phase is
 *              driven live, so the dashes appear to endlessly march/run
 *              around the pill's perimeter - "marching ants", same idea as
 *              a selection marquee in design tools. The dash+gap length is
 *              fixed at construction; a shared ValueAnimator elsewhere (see
 *              MainActivity._startNavStrokeRun()) advances dashPhase by
 *              exactly one full (dash+gap) cycle per loop, INFINITE repeat,
 *              so the motion is seamless - phase 0 and phase (dash+gap)
 *              look identical, no visible restart "pop".
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class RunningStrokeDrawable extends Drawable {                 // marching-dash rounded pill drawable

    private final float dashLenPx;                                    // length of one dash segment, px
    private final float gapLenPx;                                     // length of one gap between dashes, px

    private int fillColor;                                            // pill body fill color
    private int strokeColor;                                          // dashed border color
    private float dashPhase = 0f;                                     // current dash pattern phase offset, px

    private final Paint fillPaint   = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the pill body fill
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG); // paint for the dashed border
    private final RectF bounds = new RectF();                        // current drawable bounds, inset by half stroke width

    /**
     * Creates the running-stroke drawable.
     *
     * @param fillColor     Pill body fill color.
     * @param strokeColor   Dashed border color.
     * @param strokeWidthPx Dashed border stroke width, px.
     * @param dashLenPx     Length of one dash segment, px.
     * @param gapLenPx      Length of one gap between dashes, px.
     */
    public RunningStrokeDrawable(int fillColor, int strokeColor, float strokeWidthPx, float dashLenPx, float gapLenPx) { // stores colors/dash params
        this.fillColor = fillColor;                                    // save initial fill color
        this.strokeColor = strokeColor;                                 // save initial stroke color
        this.dashLenPx = dashLenPx;                                     // save dash segment length
        this.gapLenPx = gapLenPx;                                       // save gap segment length

        fillPaint.setStyle(Paint.Style.FILL);                          // fill paint draws a solid fill
        strokePaint.setStyle(Paint.Style.STROKE);                      // stroke paint draws an outline only
        strokePaint.setStrokeWidth(strokeWidthPx);                     // apply the configured stroke width
        strokePaint.setColor(strokeColor);                              // apply the configured stroke color
        strokePaint.setStrokeCap(Paint.Cap.ROUND);                     // rounded dash end caps
    }

    /**
     * Returns the full length of one dash+gap cycle - callers step
     * dashPhase through exactly this range per loop.
     *
     * @returns The dash+gap cycle length in px.
     */
    public float getCycleLengthPx() {                                 // returns one dash+gap cycle length
        return dashLenPx + gapLenPx;                                    // sum of dash and gap lengths
    }

    /**
     * Re-tints both fill and stroke - call on theme switch.
     *
     * @param fillColor   New pill body fill color.
     * @param strokeColor New dashed border color.
     * @returns void — updates paint colors and requests a redraw.
     */
    public void setColors(int fillColor, int strokeColor) {          // retints fill and stroke colors
        this.fillColor = fillColor;                                    // update fill color
        this.strokeColor = strokeColor;                                 // update stroke color
        strokePaint.setColor(strokeColor);                              // apply new stroke color to the paint
        invalidateSelf();                                               // request redraw with the new colors
    }

    /**
     * Advances the marching-dash animation - called every frame by the
     * shared driver animator.
     *
     * @param phase New dash pattern phase offset, px.
     * @returns void — updates {@code dashPhase} and requests a redraw.
     */
    public void setDashPhase(float phase) {                          // advances marching-ants dash phase
        this.dashPhase = phase;                                        // update phase offset
        invalidateSelf();                                               // request redraw with the new phase
    }

    /**
     * Captures the drawable's new bounds, inset by half the stroke width
     * so the dashed border draws fully inside the bounds.
     *
     * @param b New integer bounds.
     * @returns void — updates {@code bounds} as a side effect.
     */
    @Override
    protected void onBoundsChange(Rect b) {                          // Drawable lifecycle: bounds changed
        super.onBoundsChange(b);                                       // run base bounds handling first
        bounds.set(b);                                                  // cache float bounds for drawing
        // Inset by half the stroke width so the dashed border is drawn
        // fully inside the bounds, same convention as every other custom
        // stroke drawable in this app (DualColorDrawable, DualColorPillDrawable).
        bounds.inset(strokePaint.getStrokeWidth() / 2f, strokePaint.getStrokeWidth() / 2f); // inset so border stays inside bounds
    }

    /**
     * Draws the filled rounded pill body plus its dashed marching border.
     *
     * @param canvas Canvas to draw onto.
     * @returns void — paints directly to the canvas.
     */
    @Override
    public void draw(Canvas canvas) {                                 // Drawable draw callback
        if (bounds.isEmpty()) return;                                   // nothing to draw before bounds are set
        float r = bounds.height() / 2f;                                 // fully rounded pill radius (half height)

        fillPaint.setColor(fillColor);                                  // apply current fill color
        canvas.drawRoundRect(bounds, r, r, fillPaint);                  // draw the filled rounded pill body

        strokePaint.setPathEffect(new DashPathEffect(new float[]{dashLenPx, gapLenPx}, dashPhase)); // apply dash pattern at current phase
        canvas.drawRoundRect(bounds, r, r, strokePaint);                // draw the dashed border on top
    }

    /**
     * Applies a new drawable-level alpha to both fill and stroke paints.
     *
     * @param alpha New alpha value, 0-255.
     * @returns void — updates paint alphas and requests a redraw.
     */
    @Override
    public void setAlpha(int alpha) {                                 // Drawable alpha override
        fillPaint.setAlpha(alpha);                                      // apply alpha to the fill paint
        strokePaint.setAlpha(alpha);                                    // apply alpha to the stroke paint
        invalidateSelf();                                               // request redraw with the new alpha
    }

    /**
     * Applies a new color filter to both fill and stroke paints.
     *
     * @param colorFilter New color filter, may be null.
     * @returns void — updates paint filters and requests a redraw.
     */
    @Override
    public void setColorFilter(ColorFilter colorFilter) {            // Drawable color filter override
        fillPaint.setColorFilter(colorFilter);                          // apply filter to the fill paint
        strokePaint.setColorFilter(colorFilter);                        // apply filter to the stroke paint
        invalidateSelf();                                               // request redraw with the new filter
    }

    /**
     * Reports this drawable's opacity.
     *
     * @returns {@link PixelFormat#TRANSLUCENT}, since fill/stroke alpha may vary.
     */
    @Override
    @SuppressWarnings("deprecation") // still abstract on Drawable - every subclass must implement it, no replacement exists
    public int getOpacity() {                                         // Drawable opacity override
        return PixelFormat.TRANSLUCENT;                                 // conservative: alpha may not always be fully opaque
    }
}

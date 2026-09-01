package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.graphics.Canvas;                                       // canvas the pill is painted onto
import android.graphics.ColorFilter;                                  // Drawable color filter override
import android.graphics.Paint;                                        // paint objects for fill/stroke drawing
import android.graphics.PixelFormat;                                  // opacity constant returned by getOpacity()
import android.graphics.Rect;                                         // integer bounds passed to onBoundsChange
import android.graphics.RectF;                                        // float bounds used for drawing
import android.graphics.drawable.Drawable;                            // base class this drawable extends

/**
 * File:        DualColorPillDrawable.java
 * Description: Rounded-pill background split into two solid halves
 *              (left/right) - the DUAL COLOR button's own fill literally
 *              reads as "1 colour left, 1 right", same idea as
 *              DualColorDrawable but for a normal rectangular text button
 *              instead of a circular swatch (DualColorDrawable draws an
 *              oval that only fills part of a wide rect - wrong shape
 *              here). Built by drawing the SAME full rounded-rect path
 *              twice, clipped to the left half then the right half in
 *              turn - simpler than hand-building two asymmetric rounded
 *              paths, and the single continuous stroke drawn last
 *              (unclipped) keeps one unbroken border around the whole
 *              pill. Colours are meant to be driven by a slow
 *              ValueAnimator that continuously drifts to a fresh random
 *              pair - see MainActivity._startDualColorButtonCycle().
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class DualColorPillDrawable extends Drawable {                 // split-half rounded pill drawable

    private int color1;                                               // left-half fill color
    private int color2;                                               // right-half fill color

    private float strokeWidthPx = 0f;                                 // border width in px, 0 = no border

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);     // fill paint, recolored per half
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG); // border stroke paint
    private final RectF bounds = new RectF();                        // current drawable bounds

    /**
     * Creates the pill drawable with its initial two half-colors.
     *
     * @param color1 Left-half fill color.
     * @param color2 Right-half fill color.
     */
    public DualColorPillDrawable(int color1, int color2) {           // stores initial colors, configures stroke style
        this.color1 = color1;                                         // save left-half color
        this.color2 = color2;                                         // save right-half color
        strokePaint.setStyle(Paint.Style.STROKE);                     // border is drawn as a stroke, not a fill
    }

    /**
     * Sets the themed border, same convention as
     * {@link DualColorDrawable#setStroke(float, int)}.
     *
     * @param widthPx Border width in pixels.
     * @param color   Border color.
     * @returns void — updates stroke state and requests a redraw.
     */
    public void setStroke(float widthPx, int color) {                // sets themed pill border
        strokeWidthPx = widthPx;                                      // remember width for the draw() inset calculation
        strokePaint.setStrokeWidth(widthPx);                          // apply stroke width to the paint
        strokePaint.setColor(color);                                  // apply stroke color to the paint
        invalidateSelf();                                             // request redraw with the new border
    }

    /**
     * Sets both halves' colors at once and redraws - called every
     * animation frame.
     *
     * @param color1 New left-half fill color.
     * @param color2 New right-half fill color.
     * @returns void — updates fill colors and requests a redraw.
     */
    public void setColors(int color1, int color2) {                  // sets both pill halves' colors
        this.color1 = color1;                                         // update left-half color
        this.color2 = color2;                                         // update right-half color
        invalidateSelf();                                             // request redraw with the new colors
    }

    /**
     * Captures the drawable's new bounds.
     *
     * @param b New integer bounds.
     * @returns void — updates {@code bounds} as a side effect.
     */
    @Override
    protected void onBoundsChange(Rect b) {                          // Drawable lifecycle: bounds changed
        super.onBoundsChange(b);                                      // run base bounds handling first
        bounds.set(b);                                                 // cache float bounds for drawing
    }

    /**
     * Draws the split-half rounded pill plus its optional border.
     *
     * @param canvas Canvas to draw onto.
     * @returns void — paints directly to the canvas.
     */
    @Override
    public void draw(Canvas canvas) {                                 // Drawable draw callback
        if (bounds.isEmpty()) return;                                  // nothing to draw before bounds are set

        float r    = bounds.height() / 2f; // fully rounded pill (radius = half height)
        float midX = bounds.centerX();                                 // x coordinate splitting left/right halves

        canvas.save();                                                  // save canvas state before clipping to left half
        canvas.clipRect(bounds.left, bounds.top, midX, bounds.bottom); // clip to the left half only
        paint.setColor(color1);                                        // recolor paint for the left half
        canvas.drawRoundRect(bounds, r, r, paint);                     // draw full rounded rect, clipped to left half
        canvas.restore();                                               // restore canvas state after left-half clip

        canvas.save();                                                  // save canvas state before clipping to right half
        canvas.clipRect(midX, bounds.top, bounds.right, bounds.bottom); // clip to the right half only
        paint.setColor(color2);                                        // recolor paint for the right half
        canvas.drawRoundRect(bounds, r, r, paint);                     // draw full rounded rect, clipped to right half
        canvas.restore();                                               // restore canvas state after right-half clip

        if (strokeWidthPx > 0f) {                                       // only draw a border if one was configured
            RectF strokeBounds = new RectF(bounds);                    // copy of bounds for the inset border rect
            strokeBounds.inset(strokeWidthPx / 2f, strokeWidthPx / 2f); // inset by half stroke width so border sits inside bounds
            float strokeR = strokeBounds.height() / 2f;                 // rounded corner radius for the border rect
            canvas.drawRoundRect(strokeBounds, strokeR, strokeR, strokePaint); // draw the single unbroken border
        }
    }

    /**
     * Applies a new drawable-level alpha.
     *
     * @param alpha New alpha value, 0-255.
     * @returns void — updates paint alpha and requests a redraw.
     */
    @Override
    public void setAlpha(int alpha) {                                 // Drawable alpha override
        paint.setAlpha(alpha);                                         // apply alpha to the fill paint
        invalidateSelf();                                              // request redraw with the new alpha
    }

    /**
     * Applies a new color filter.
     *
     * @param colorFilter New color filter, may be null.
     * @returns void — updates paint filter and requests a redraw.
     */
    @Override
    public void setColorFilter(ColorFilter colorFilter) {            // Drawable color filter override
        paint.setColorFilter(colorFilter);                             // apply filter to the fill paint
        invalidateSelf();                                              // request redraw with the new filter
    }

    /**
     * Reports this drawable's opacity.
     *
     * @returns {@link PixelFormat#TRANSLUCENT}, since fill alpha may vary.
     */
    @Override
    @SuppressWarnings("deprecation") // still abstract on Drawable - every subclass must implement it, no replacement exists
    public int getOpacity() {                                         // Drawable opacity override
        return PixelFormat.TRANSLUCENT;                                // conservative: alpha may not always be fully opaque
    }
}

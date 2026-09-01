package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.graphics.Canvas;                                       // canvas the swatch is painted onto
import android.graphics.ColorFilter;                                  // Drawable color filter override
import android.graphics.LinearGradient;                               // hard-edge gradient shader for the split
import android.graphics.Paint;                                        // paint objects for fill/stroke drawing
import android.graphics.PixelFormat;                                  // opacity constant returned by getOpacity()
import android.graphics.Rect;                                         // integer bounds passed to onBoundsChange
import android.graphics.RectF;                                        // float bounds used for drawing
import android.graphics.Shader;                                       // tile mode constant for the gradient
import android.graphics.drawable.Drawable;                            // base class this drawable extends

/**
 * File:        DualColorDrawable.java
 * Description: Circular dual-colour swatch with a HARD split at an
 *              arbitrary angle. Why this exists instead of the old
 *              &lt;shape&gt;&lt;gradient&gt; / GradientDrawable approach
 *              (R.drawable._btn_dualcolor): both android:angle in XML and
 *              GradientDrawable.Orientation are restricted to multiples of
 *              45 degrees (0/45/90/.../315). A 15 degree split is not one
 *              of those, so it has to be built by hand with a Paint +
 *              LinearGradient Shader instead, which accepts any angle.
 *
 *              Drop-in usage, same shape as the old pattern:
 *                DualColorDrawable dr = new DualColorDrawable(15f);
 *                button.setBackground(dr);
 *                dr.setColors(c1, c2);   // instead of dr.setColors(new
 *                                        // int[]{c1,c1,c1,c1,c2,c2,c2,c2})
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class DualColorDrawable extends Drawable {                     // hard-split circular dual-color swatch

    private float angleDeg;                                           // split angle in degrees; 0 = left/right, 90 = top/bottom

    /**
     * When true, draws two separate overlapping circles (venn pair)
     * instead of one circle with a hard split. Used for the random
     * button only - the venn pair is what makes it visually distinct
     * from every solid saved-colour circle in the row, no label needed.
     */
    private boolean vennMode = false;                                 // true = venn-pair rendering instead of split circle

    private int color1 = 0xFF6B5F52; // warm grey placeholder — overwritten by setColors() before first draw
    private int color2 = 0xFF8C8073; // warm grey placeholder — overwritten by setColors() before first draw

    /**
     * Themed border, mirroring the 2dp stroke every other LED/colour
     * button has via GradientDrawable's android:stroke. GradientDrawable
     * can't be reused here (see class doc - arbitrary split angle), so
     * the same outline has to be painted by hand.
     */
    private float strokeWidthPx = 0f;                                 // border width in px, 0 = no border
    private int   strokeColor   = 0x00000000;                         // border color, transparent until set

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);     // fill paint, holds the split-gradient shader
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG); // border stroke paint
    private final RectF ovalBounds = new RectF();                    // current drawable bounds

    /**
     * Creates the swatch drawable with a fixed split angle.
     *
     * @param angleDeg Split angle in degrees; 0 = left/right, 90 = top/bottom.
     */
    public DualColorDrawable(float angleDeg) {                       // stores the split angle, configures stroke style
        this.angleDeg = angleDeg;                                      // remember the split angle
        strokePaint.setStyle(Paint.Style.STROKE);                      // border is drawn as a stroke, not a fill
    }

    /**
     * Sets the themed border colour/width. Call again after every theme
     * switch (ThemeManager.getColor() result changes) - width is in
     * pixels, e.g. 2 * density for a 2dp border matching _btn_led/etc.
     *
     * @param widthPx Border width in pixels.
     * @param color   Border color.
     * @returns void — updates stroke state and requests a redraw.
     */
    public void setStroke(float widthPx, int color) {                // sets themed circular border
        this.strokeWidthPx = widthPx;                                  // remember width for the draw() inset calculation
        this.strokeColor = color;                                      // remember border color
        strokePaint.setStrokeWidth(widthPx);                           // apply stroke width to the paint
        strokePaint.setColor(color);                                   // apply stroke color to the paint
        invalidateSelf();                                              // request redraw with the new border
    }

    /**
     * Sets both halves of the split at once and redraws.
     *
     * @param color1 New first-half color.
     * @param color2 New second-half color.
     * @returns void — rebuilds the split shader and requests a redraw.
     */
    public void setColors(int color1, int color2) {                  // sets split colors, rebuilds shader
        this.color1 = color1;                                          // update first-half color
        this.color2 = color2;                                          // update second-half color
        _rebuildShader();                                               // rebuild the gradient shader with new colors
        invalidateSelf();                                              // request redraw with the new shader
    }

    /**
     * Switches between split-circle (false) and venn-pair (true)
     * rendering.
     *
     * @param vennMode True to draw two overlapping circles instead of a split.
     * @returns void — updates rendering mode and requests a redraw.
     */
    public void setVennMode(boolean vennMode) {                      // switches split-circle vs venn-pair rendering
        this.vennMode = vennMode;                                      // update rendering mode flag
        invalidateSelf();                                              // request redraw in the new mode
    }

    /**
     * Captures the drawable's new bounds and rebuilds the split shader.
     *
     * @param bounds New integer bounds.
     * @returns void — updates {@code ovalBounds} and rebuilds the shader.
     */
    @Override
    protected void onBoundsChange(Rect bounds) {                     // Drawable lifecycle: bounds changed
        super.onBoundsChange(bounds);                                  // run base bounds handling first
        ovalBounds.set(bounds);                                        // cache float bounds for drawing
        _rebuildShader();                                              // rebuild shader for the new bounds/geometry
    }

    /**
     * Builds a LinearGradient running ALONG angleDeg, with both colours
     * stacked right at the midpoint (0.4999 / 0.5001) instead of blending -
     * that's what turns a smooth gradient into a hard edge, same visual
     * result the old 8-stop GradientDrawable trick gave, just at any
     * angle.
     *
     * @returns void — updates {@code paint}'s shader as a side effect.
     */
    private void _rebuildShader() {                                   // builds hard-edge LinearGradient at the split angle
        if (ovalBounds.isEmpty()) return;                              // nothing to build before bounds are set

        float cx = ovalBounds.centerX();                               // swatch center x
        float cy = ovalBounds.centerY();                               // swatch center y
        // Half-diagonal: long enough that the split line always crosses
        // the whole circle, regardless of angle.
        float r = (float) Math.hypot(ovalBounds.width(), ovalBounds.height()) / 2f; // gradient half-length, covers any angle

        double rad = Math.toRadians(angleDeg);                         // convert split angle to radians
        float dx = (float) (Math.cos(rad) * r);                        // gradient endpoint offset x
        float dy = (float) (Math.sin(rad) * r);                        // gradient endpoint offset y

        Shader shader = new LinearGradient(
                cx - dx, cy - dy, cx + dx, cy + dy,                    // gradient runs through the center along the split angle
                new int[]{color1, color1, color2, color2},              // solid color1 up to midpoint, then solid color2
                new float[]{0f, 0.4999f, 0.5001f, 1f},                  // near-instant transition at the midpoint = hard edge
                Shader.TileMode.CLAMP);                                  // clamp edges beyond the gradient's own bounds
        paint.setShader(shader);                                        // apply the rebuilt shader to the fill paint
    }

    /**
     * Draws either a hard-split circle or a venn pair of overlapping
     * circles, plus their optional borders.
     *
     * @param canvas Canvas to draw onto.
     * @returns void — paints directly to the canvas.
     */
    @Override
    public void draw(Canvas canvas) {                                 // Drawable draw callback
        if (vennMode) {                                                 // venn-pair rendering mode
            float r       = Math.min(ovalBounds.width(), ovalBounds.height()) * 0.34f; // each circle's radius
            float overlap = r * 0.55f;                                  // horizontal offset controlling overlap amount
            float cy      = ovalBounds.centerY();                       // shared vertical center for both circles
            float cx1     = ovalBounds.centerX() - overlap;             // first circle's center x
            float cx2     = ovalBounds.centerX() + overlap;             // second circle's center x

            paint.setShader(null);                                      // venn mode paints solid fills, not the split shader
            paint.setColor(color1);                                     // recolor paint for the first circle
            canvas.drawCircle(cx1, cy, r, paint);                       // draw first circle
            paint.setColor(color2);                                     // recolor paint for the second circle
            canvas.drawCircle(cx2, cy, r, paint);                       // draw second circle

            if (strokeWidthPx > 0f) {                                    // only draw borders if one was configured
                float strokeR = r - strokeWidthPx / 2f;                  // inset radius so border sits inside each circle
                canvas.drawCircle(cx1, cy, strokeR, strokePaint);        // draw first circle's border
                canvas.drawCircle(cx2, cy, strokeR, strokePaint);        // draw second circle's border
            }
        } else {                                                        // hard-split single-circle rendering mode
            canvas.drawOval(ovalBounds, paint);                         // draw the circle with the split-gradient shader

            if (strokeWidthPx > 0f) {                                    // only draw a border if one was configured
                // Inset by half the stroke width so the border is drawn
                // fully inside the bounds, same as GradientDrawable's
                // android:stroke behaviour on every other LED button.
                RectF strokeBounds = new RectF(ovalBounds);              // copy of bounds for the inset border oval
                strokeBounds.inset(strokeWidthPx / 2f, strokeWidthPx / 2f); // inset by half stroke width
                canvas.drawOval(strokeBounds, strokePaint);              // draw the border oval
            }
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

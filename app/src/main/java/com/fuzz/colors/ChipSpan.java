package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        ChipSpan.java
 * Description: Rounded value pill drawn inline in a console line. Replaces
 *              one [bracketed] token from an Arduino log line with a filled,
 *              rounded chip. Built once per line by ConsoleAdapter at
 *              append() time and cached inside the line's Spannable - the
 *              row only ever calls setText() on bind, so draw() runs on
 *              scroll only. Colours are decided by the caller
 *              (ConsoleAdapter._chipColors), not here: this class is pure
 *              geometry + paint.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.graphics.Canvas;                                       // canvas the chip is painted onto
import android.graphics.Paint;                                        // paint objects for fill/text drawing
import android.graphics.RectF;                                        // float rect used for the pill's rounded bounds
import android.text.style.ReplacementSpan;                            // base class replacing a text run with custom drawing

import androidx.annotation.NonNull;                                   // marks non-null override parameters

final class ChipSpan extends ReplacementSpan {                        // draws one bracketed token as a rounded pill

    private static final float PAD_H = 4f;                            // horizontal padding inside the pill, dp
    private static final float PAD_V = 1.5f;                          // vertical padding above/below text baseline box, dp
    private static final float RADIUS = 3f;                           // pill corner radius, dp
    private static final float GAP = 1.5f;                            // gap left outside the pill so adjacent chips don't touch, dp

    private static final Paint FILL = new Paint(Paint.ANTI_ALIAS_FLAG); // shared fill paint for the pill body, reused across every chip
    private static final RectF BOX = new RectF();                     // shared pill bounds rect, recomputed per draw

    private final String text;                                        // chip label, bracket contents with brackets already stripped
    private final int bg;                                              // pill fill colour, ARGB
    private final int fg;                                              // label text colour, ARGB
    private final float d;                                             // display density, used to convert the dp constants above

    /**
     * Creates a chip span for one bracketed console-log token.
     *
     * @param text     Chip label (bracket contents).
     * @param bg       Pill fill colour, ARGB.
     * @param fg       Label colour, ARGB.
     * @param density  Display density (Resources.getDisplayMetrics().density).
     */
    ChipSpan(String text, int bg, int fg, float density) {            // stores label, colours, and density for later draw() calls
        this.text = text;                                              // save chip label
        this.bg   = bg;                                                // save fill colour
        this.fg   = fg;                                                // save text colour
        this.d    = density;                                           // save density for dp conversion
    }

    /**
     * Measures the pill's total advance width and fills in the line metrics
     * it needs. Filling in {@code fm} is not optional: a line whose text is
     * entirely covered by ReplacementSpans has no plain characters left to
     * supply ascent and descent, so leaving fm untouched collapses that row
     * to zero height and the line renders blank. That is exactly what
     * happens to a message like "{#R}NOT AVAILABLE{##}", where the colour
     * run covers everything and is promoted to a single chip.
     *
     * @param paint Paint the surrounding text is drawn with.
     * @param t     Full source text (unused here beyond the span range).
     * @param start Start index of this span's replaced range.
     * @param end   End index of this span's replaced range.
     * @param fm    Line font metrics to fill in, or null if not needed.
     * @returns     The pill's total advance width in pixels.
     */
    @Override
    public int getSize(@NonNull Paint paint, CharSequence t, int start, int end,
                       Paint.FontMetricsInt fm) {                      // ReplacementSpan hook: measure this chip's width
        if (fm != null) {                                              // caller wants line metrics filled in
            Paint.FontMetricsInt pm = paint.getFontMetricsInt();        // read the surrounding text's font metrics
            int pad = Math.round(PAD_V * d);                            // convert vertical padding dp to px
            fm.ascent = fm.top    = pm.ascent  - pad;                   // extend ascent/top by the pill's padding
            fm.descent = fm.bottom = pm.descent + pad;                  // extend descent/bottom by the pill's padding
        }
        return Math.round(paint.measureText(text) + (PAD_H * 2 + GAP * 2) * d); // text width plus padding and outer gap, in px
    }

    /**
     * Draws the pill body then the label, restoring the caller's paint
     * colour afterward so later spans on the same line aren't affected.
     *
     * @param canvas Canvas to draw onto.
     * @param t      Full source text (unused here beyond the span range).
     * @param start  Start index of this span's replaced range.
     * @param end    End index of this span's replaced range.
     * @param x      X position where this span begins.
     * @param top    Top of the current line, in pixels.
     * @param y      Baseline Y position of the current line.
     * @param bottom Bottom of the current line, in pixels.
     * @param paint  Paint the surrounding text is drawn with.
     */
    @Override
    public void draw(@NonNull Canvas canvas, CharSequence t, int start, int end,
                     float x, int top, int y, int bottom, @NonNull Paint paint) { // ReplacementSpan hook: render this chip
        Paint.FontMetrics fm = paint.getFontMetrics();                 // read float font metrics for precise box placement

        BOX.left   = x + GAP * d;                                      // start box after the outer gap
        BOX.right  = BOX.left + paint.measureText(text) + PAD_H * 2 * d; // extend box by text width plus horizontal padding
        BOX.top    = y + fm.ascent  - PAD_V * d;                       // box top from baseline ascent minus vertical padding
        BOX.bottom = y + fm.descent + PAD_V * d;                       // box bottom from baseline descent plus vertical padding

        FILL.setColor(bg);                                             // set shared fill paint to this chip's background colour
        canvas.drawRoundRect(BOX, RADIUS * d, RADIUS * d, FILL);        // paint the rounded pill body

        int prev = paint.getColor();                                   // remember caller's current paint colour
        paint.setColor(fg);                                             // switch to this chip's label colour
        canvas.drawText(text, BOX.left + PAD_H * d, y, paint);          // draw the label inset by horizontal padding
        paint.setColor(prev);                                           // restore caller's paint colour for later spans
    }
}

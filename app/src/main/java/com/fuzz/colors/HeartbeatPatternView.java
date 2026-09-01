package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.content.Context;                                       // Android context, required by every View constructor
import android.graphics.Canvas;                                       // canvas the pattern is painted onto
import android.graphics.Color;                                        // color component extraction (alpha channel)
import android.graphics.Paint;                                        // paint objects for segment/outline stroking
import android.graphics.Path;                                         // vector path type used for each segment shape
import android.util.AttributeSet;                                     // XML attribute set for inflated-view constructors
import android.view.View;                                             // base class this custom view extends

import androidx.annotation.Nullable;                                  // marks nullable AttributeSet parameters

/**
 * File:        HeartbeatPatternView.java
 * Description: Custom view that renders a heartbeat LED pattern with 18
 *              individually controllable segments. 1:1 path mapping matching
 *              the original SVG curve coordinates and proportions. Supports
 *              static color, dual color (9/9 split), and a select-stroke
 *              outline traced on the pattern itself (not a button-style
 *              border), driven frame-by-frame by LEDManager's shared
 *              selection pulse so it blinks in the exact same phase/color as
 *              every other LED.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class HeartbeatPatternView extends View {                      // renders the 18-segment HB heartbeat curve

    private Paint segmentPaint;                                       // stroke paint reused for all 18 segments, recolored per segment
    private Paint selectStrokePaint;                                  // stroke paint for the selection outline traced along the same paths
    private int[] segmentColors = new int[18];                        // current color of each of the 18 segments

    private static final int COLOR_OFF = 0xFF444444;                  // default "off" segment color (dark gray)
    private static final int COLOR_ON = 0xFFFF2A55;                   // default "on" segment color (heartbeat red)

    private Path[] segmentPaths;                                      // the 18 pre-built segment Path objects, SVG-matched

    public static final int[] PIXEL_INDICES = {5, 8, 12, 18, 29, 50, 61, 67, 80, 108, 122, 126, 136, 154, 162, 165, 169, 173}; // physical HB pixel index each segment maps to

    private boolean isSelected = false;                               // whether the selection outline is currently shown
    private int selectStrokeColor = 0x00FFFFFF;                       // current selection outline color, alpha included, pushed by LEDManager's pulse
    private float selectStrokeExtraWidthPx = 0f;                      // extra outline width per side, pushed by LEDManager's pulse

    private boolean isDualColorMode = false;                          // true while segments are split left/right instead of one solid color
    private int dualColorLeft = COLOR_ON;                             // left-half (segments 0-8) color in dual mode
    private int dualColorRight = COLOR_ON;                            // right-half (segments 9-17) color in dual mode

    /**
     * Creates the view programmatically (no XML attributes).
     *
     * @param context Android context.
     */
    public HeartbeatPatternView(Context context) {                    // single-arg constructor
        super(context);                                                // call superclass constructor
        init();                                                        // initialize view state and paths
    }

    /**
     * Creates the view from an XML layout with attributes.
     *
     * @param context Android context.
     * @param attrs   Inflated XML attribute set, may be null.
     */
    public HeartbeatPatternView(Context context, @Nullable AttributeSet attrs) { // two-arg constructor
        super(context, attrs);                                        // call superclass constructor
        init();                                                        // initialize view state and paths
    }

    /**
     * Creates the view from an XML layout with attributes and a style
     * attribute.
     *
     * @param context      Android context.
     * @param attrs        Inflated XML attribute set, may be null.
     * @param defStyleAttr Default style attribute resource id.
     */
    public HeartbeatPatternView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) { // three-arg constructor
        super(context, attrs, defStyleAttr);                          // call superclass constructor
        init();                                                        // initialize view state and paths
    }

    /**
     * Initializes the segment/outline paints and default segment colors, and
     * builds the 18 segment paths. Called once from every constructor.
     *
     * @returns void — mutates this view's paint and path fields as a side effect.
     */
    private void init() {                                              // shared constructor initialization
        segmentPaint = new Paint();                                    // create the segment stroke paint
        segmentPaint.setStyle(Paint.Style.STROKE);                     // segments are drawn as strokes, not fills
        segmentPaint.setStrokeCap(Paint.Cap.ROUND);                    // rounded stroke end caps
        segmentPaint.setStrokeJoin(Paint.Join.ROUND);                  // rounded stroke joins
        segmentPaint.setStrokeWidth(7.5f);                             // fixed segment stroke width, matches SVG proportions
        segmentPaint.setAntiAlias(true);                               // smooth stroke edges

        selectStrokePaint = new Paint();                               // create the selection outline paint
        selectStrokePaint.setStyle(Paint.Style.STROKE);                // outline is a stroke, not a fill
        selectStrokePaint.setStrokeCap(Paint.Cap.ROUND);               // rounded outline end caps
        selectStrokePaint.setStrokeJoin(Paint.Join.ROUND);             // rounded outline joins
        selectStrokePaint.setAntiAlias(true);                          // smooth outline edges

        for (int i = 0; i < segmentColors.length; i++) {               // walk every segment slot
            segmentColors[i] = COLOR_OFF;                               // default every segment to the "off" color
        }

        createSegmentPaths();                                          // build the 18 segment Path objects
    }

    /**
     * Constructs the 18 segment {@link Path} objects with exact 1:1 SVG
     * bezier control points, matching the original heartbeat curve artwork.
     *
     * @returns void — populates {@code segmentPaths} as a side effect.
     */
    private void createSegmentPaths() {                                // build all 18 segment paths, SVG-matched
        segmentPaths = new Path[18];                                   // allocate the 18-slot path array

        // Segment 1: Pixel 5 (Baseline start line: 0 -> 25)
        Path p1 = new Path();                                          // create path 1
        p1.moveTo(0f, 200f);                                           // move to starting canvas coordinate
        p1.lineTo(25f, 200f);                                          // draw horizontal line to pixel 5
        segmentPaths[0] = p1;                                          // assign to segment index 0

        // Segment 2: Pixel 8 (Upward curve of 1st small bump: 25 -> 40)
        Path p2 = new Path();                                          // create path 2
        p2.moveTo(25f, 200f);                                          // move to start of bump
        p2.quadTo(32.5f, 155f, 40f, 155f);                             // quad curve up to small peak
        segmentPaths[1] = p2;                                          // assign to segment index 1

        // Segment 3: Pixel 12 (Downward curve of 1st small bump: 40 -> 55)
        Path p3 = new Path();                                          // create path 3
        p3.moveTo(40f, 155f);                                          // move to peak of small bump
        p3.quadTo(47.5f, 155f, 55f, 200f);                             // quad curve down to baseline
        segmentPaths[2] = p3;                                          // assign to segment index 2

        // Segment 4: Pixel 18 (Baseline line: 55 -> 90)
        Path p4 = new Path();                                          // create path 4
        p4.moveTo(55f, 200f);                                          // move to baseline connection point
        p4.lineTo(90f, 200f);                                          // draw straight line along baseline
        segmentPaths[3] = p4;                                          // assign to segment index 3

        // Segment 5: Pixel 29 (Rising cubic curve to Peak 1: 90 -> 140)
        Path p5 = new Path();                                          // create path 5
        p5.moveTo(90f, 200f);                                          // move to start of rise
        p5.cubicTo(115f, 200f, 115f, 65f, 140f, 65f);                  // cubic curve to Peak 1
        segmentPaths[4] = p5;                                          // assign to segment index 4

        // Segment 6: Pixel 50 (Descending curve to Valley 1: 140 -> 175)
        Path p6 = new Path();                                          // create path 6
        p6.moveTo(140f, 65f);                                          // move to Peak 1
        p6.cubicTo(165f, 65f, 150f, 330f, 175f, 330f);                 // cubic curve down to Valley 1
        segmentPaths[5] = p6;                                          // assign to segment index 5

        // Segment 7: Pixel 61 (Rising curve back to baseline: 175 -> 210)
        Path p7 = new Path();                                          // create path 7
        p7.moveTo(175f, 330f);                                         // move to Valley 1
        p7.cubicTo(200f, 330f, 190f, 200f, 210f, 200f);                // cubic curve up to baseline
        segmentPaths[6] = p7;                                          // assign to segment index 6

        // Segment 8: Pixel 67 (Baseline line: 210 -> 255)
        Path p8 = new Path();                                          // create path 8
        p8.moveTo(210f, 200f);                                         // move to baseline point
        p8.lineTo(255f, 200f);                                         // draw straight line along baseline
        segmentPaths[7] = p8;                                          // assign to segment index 7

        // Segment 9: Pixel 80 (Rising curve to Main Peak 2: 255 -> 305)
        Path p9 = new Path();                                          // create path 9
        p9.moveTo(255f, 200f);                                         // move to start of main pulse
        p9.cubicTo(280f, 200f, 280f, 35f, 305f, 35f);                  // cubic curve up to main peak
        segmentPaths[8] = p9;                                          // assign to segment index 8

        // Segment 10: Pixel 108 (Descending curve to Main Valley 2: 305 -> 350)
        Path p10 = new Path();                                         // create path 10
        p10.moveTo(305f, 35f);                                         // move to main peak
        p10.cubicTo(330f, 35f, 325f, 365f, 350f, 365f);                // cubic curve down to lowest valley
        segmentPaths[9] = p10;                                         // assign to segment index 9

        // Segment 11: Pixel 122 (Rising curve back to baseline: 350 -> 390)
        Path p11 = new Path();                                         // create path 11
        p11.moveTo(350f, 365f);                                        // move to main valley
        p11.cubicTo(375f, 365f, 370f, 200f, 390f, 200f);               // cubic curve up to baseline
        segmentPaths[10] = p11;                                        // assign to segment index 10

        // Segment 12: Pixel 126 (Baseline line: 390 -> 425)
        Path p12 = new Path();                                         // create path 12
        p12.moveTo(390f, 200f);                                        // move to baseline connection point
        p12.lineTo(425f, 200f);                                        // straight line along baseline
        segmentPaths[11] = p12;                                        // assign to segment index 11

        // Segment 13: Pixel 136 (Rising curve to Peak 3: 425 -> 470)
        Path p13 = new Path();                                         // create path 13
        p13.moveTo(425f, 200f);                                        // move to start of 3rd wave
        p13.cubicTo(450f, 200f, 445f, 75f, 470f, 75f);                 // cubic curve up to Peak 3
        segmentPaths[12] = p13;                                        // assign to segment index 12

        // Segment 14: Pixel 154 (Descending curve to Valley 3: 470 -> 510)
        Path p14 = new Path();                                         // create path 14
        p14.moveTo(470f, 75f);                                         // move to Peak 3
        p14.cubicTo(495f, 75f, 485f, 280f, 510f, 280f);                // cubic curve down to Valley 3
        segmentPaths[13] = p14;                                        // assign to segment index 13

        // Segment 15: Pixel 162 (Rising curve back to baseline: 510 -> 545)
        Path p15 = new Path();                                         // create path 15
        p15.moveTo(510f, 280f);                                        // move to Valley 3
        p15.cubicTo(535f, 280f, 525f, 200f, 545f, 200f);               // cubic curve up to baseline
        segmentPaths[14] = p15;                                        // assign to segment index 14

        // Segment 16: Pixel 165 (Baseline line: 545 -> 565)
        Path p16 = new Path();                                         // create path 16
        p16.moveTo(545f, 200f);                                        // move to baseline point
        p16.lineTo(565f, 200f);                                        // line along baseline
        segmentPaths[15] = p16;                                        // assign to segment index 15

        // Segment 17: Pixel 169 (Upward curve for final bump: 565 -> 580)
        Path p17 = new Path();                                         // create path 17
        p17.moveTo(565f, 200f);                                        // move to start of final bump
        p17.quadTo(572.5f, 155f, 580f, 155f);                          // quad curve up to final peak
        segmentPaths[16] = p17;                                        // assign to segment index 16

        // Segment 18: Pixel 173 (Downward curve and end baseline: 580 -> 615)
        Path p18 = new Path();                                         // create path 18
        p18.moveTo(580f, 155f);                                        // move to peak of final bump
        p18.quadTo(587.5f, 155f, 595f, 200f);                          // quad curve down to baseline
        p18.lineTo(615f, 200f);                                        // final line to end of view
        segmentPaths[17] = p18;                                        // assign to segment index 17
    }

    /**
     * Draws the selection outline (if active) beneath the 18 colored
     * segments, scaled to fit the view's current size against the SVG's
     * fixed 615x400 coordinate space.
     *
     * @param canvas Canvas to draw onto.
     * @returns void — paints directly to the canvas.
     */
    @Override
    protected void onDraw(Canvas canvas) {                             // View draw callback
        super.onDraw(canvas);                                          // run base View drawing first

        float scaleX = getWidth() / 615f;                              // scale factor from SVG width to view width
        float scaleY = getHeight() / 400f;                             // scale factor from SVG height to view height

        canvas.save();                                                 // save canvas state before scaling
        canvas.scale(scaleX, scaleY);                                  // apply the SVG-to-view scale

        // Select-stroke outline traced along the same paths, underneath the segment
        // colors, so selecting HB highlights the pattern itself instead of a button box.
        if (isSelected && Color.alpha(selectStrokeColor) > 0) {        // only draw outline while selected and visible
            selectStrokePaint.setColor(selectStrokeColor);              // apply the pulse-driven outline color
            selectStrokePaint.setStrokeWidth(
                    (segmentPaint.getStrokeWidth() + selectStrokeExtraWidthPx * 2) / scaleX); // outline width, un-scaled back to canvas space
            for (Path p : segmentPaths) {                                // walk every segment path
                canvas.drawPath(p, selectStrokePaint);                   // draw this segment's outline
            }
        }

        for (int i = 0; i < segmentPaths.length; i++) {                // walk every segment
            segmentPaint.setColor(segmentColors[i]);                    // recolor shared paint for this segment
            canvas.drawPath(segmentPaths[i], segmentPaint);             // draw this segment's colored stroke
        }

        canvas.restore();                                              // restore canvas state after scaling
    }

    /**
     * Sets the color of a single segment.
     *
     * @param segmentIndex Segment index (0-17).
     * @param color        Color to set (ARGB format).
     * @returns void — updates {@code segmentColors} and requests a redraw.
     */
    public void setSegmentColor(int segmentIndex, int color) {         // sets color for one segment
        if (segmentIndex >= 0 && segmentIndex < segmentColors.length) { // guard against out-of-range index
            segmentColors[segmentIndex] = color;                        // assign new color value
            invalidate();                                                // request redraw of view
        }
    }

    /**
     * Sets every segment to the same solid color, leaving dual-color mode.
     *
     * @param color Color to apply to all 18 segments (ARGB format).
     * @returns void — updates {@code segmentColors} and requests a redraw.
     */
    public void setStaticColor(int color) {                            // applies one solid color to all segments
        isDualColorMode = false;                                        // leave dual-color mode
        for (int i = 0; i < segmentColors.length; i++) {                // walk every segment
            segmentColors[i] = color;                                    // assign the single color
        }
        invalidate();                                                   // request redraw of view
    }

    /**
     * Splits the 18 segments 9/9 into a left color and a right color,
     * entering dual-color mode.
     *
     * @param leftColor  Color applied to segments 0-8 (ARGB format).
     * @param rightColor Color applied to segments 9-17 (ARGB format).
     * @returns void — updates {@code segmentColors} and requests a redraw.
     */
    public void setDualColor(int leftColor, int rightColor) {          // splits segments into left/right halves
        isDualColorMode = true;                                         // enter dual-color mode
        dualColorLeft = leftColor;                                      // remember left half color
        dualColorRight = rightColor;                                    // remember right half color

        for (int i = 0; i < segmentColors.length; i++) {                // walk every segment
            if (i < 9) {                                                  // first 9 segments are the left half
                segmentColors[i] = leftColor;                             // paint with left color
            } else {                                                      // remaining 9 segments are the right half
                segmentColors[i] = rightColor;                            // paint with right color
            }
        }
        invalidate();                                                   // request redraw of view
    }

    /**
     * Marks HB as selected/deselected. The actual blink color+width is
     * pushed every frame via {@link #setSelectStroke(int, float)} by
     * LEDManager's shared pulse animator - this just toggles whether that
     * outline is drawn at all, so deselecting hides it immediately
     * regardless of the last pushed alpha.
     *
     * @param selected Whether HB is currently selected.
     * @returns void — updates selection state and requests a redraw.
     */
    public void setSelected(boolean selected) {                        // toggles whether the selection outline is drawn
        this.isSelected = selected;                                     // store new selection state
        if (!selected) {                                                 // deselecting hides outline immediately
            selectStrokeColor = 0x00FFFFFF;                              // reset outline to fully transparent
        }
        invalidate();                                                   // request redraw of view
    }

    /**
     * Called every frame by LEDManager's shared selection-pulse animator
     * (the same one that drives every other LED's blinking border), so HB's
     * outline stays in identical phase and color instead of running its own
     * animation.
     *
     * @param argbColor    Current pulse color, alpha included (e.g. accent
     *                     color breathing between the shared min/max alpha).
     * @param extraWidthPx Extra outline width added on each side of the
     *                     segment line, in real pixels (same value used for
     *                     other LEDs' stroke).
     * @returns void — updates outline color/width and requests a redraw.
     */
    public void setSelectStroke(int argbColor, float extraWidthPx) {   // receives per-frame pulse outline state
        this.selectStrokeColor = argbColor;                             // store this frame's outline color
        this.selectStrokeExtraWidthPx = extraWidthPx;                   // store this frame's extra outline width
        invalidate();                                                   // request redraw of view
    }
}

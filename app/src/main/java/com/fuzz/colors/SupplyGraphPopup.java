package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.app.Activity;                                          // used to check finishing/destroyed state before showing
import android.content.Context;                                       // Android context for resources/services
import android.graphics.Canvas;                                       // drawing surface of the graph
import android.graphics.DashPathEffect;                               // dashed limit lines
import android.graphics.Paint;                                        // line/text style
import android.graphics.Path;                                         // the reading lines
import android.graphics.Typeface;                                     // bold/monospace text
import android.graphics.drawable.ColorDrawable;                       // transparent PopupWindow background
import android.graphics.drawable.GradientDrawable;                    // rounded card/button backgrounds
import android.os.Handler;                                            // 0.5 s repaint/renew timer
import android.os.Looper;                                             // main looper for the timer
import android.os.SystemClock;                                        // time base of the graph
import android.util.TypedValue;                                       // sp-unit text size helper
import android.view.Gravity;                                          // text alignment and popup placement
import android.view.View;                                             // graph base class
import android.view.WindowManager;                                    // BadTokenException handling and dim-behind flag
import android.widget.LinearLayout;                                   // layout containers
import android.widget.PopupWindow;                                    // the popup window itself
import android.widget.TextView;                                       // header/values/buttons

import java.util.ArrayList;                                           // the readings
import java.util.Locale;                                              // decimal point, whatever the phone's language

import com.fuzz.colors.protocol.ProtocolOpcodes;                       // TELEM_POWER_TEST payload

/**
 * File:        SupplyGraphPopup.java
 * Description: Live graph of the 12 V supply, opened by a tap on the supply
 *              pill in the TERM tab. One graph, two lines (voltage on the
 *              left scale, current on the right one) for 2 minutes, one
 *              reading every 0.5 s, with fixed limit lines and the extremes
 *              marked. It only measures, it never changes the LEDs or the
 *              diffuser.
 *
 *              While open it keeps the board's SET_POWER_TEST measuring mode
 *              alive; the board ends it by itself 6 s after the last command.
 *              No answer from the board = dashes and a gap in the lines,
 *              no sensor on the board = zeros.
 * Author:      FuzzBC
 * Date:        2026-12-31
 */
public class SupplyGraphPopup {                                       // live supply voltage/current graph

    private static final float LIMIT_V_MAX = 12.5f;                  // highest good voltage, V
    private static final float LIMIT_V_MIN = 11.0f;                  // lowest good voltage, V
    private static final float LIMIT_A_MAX = 3.2f;                   // highest current, A - also the most the sensor can measure
    private static final int   DURATION_S  = 120;                    // length of the graph, seconds
    private static final int   TICK_MS     = 500;                    // repaint interval
    private static final int   RENEW_MS    = 2000;                   // "still here" interval, the board waits 6 s
    private static final int   SILENT_MS   = 3000;                   // no reading for this long = no answer
    private static final float GAP_S       = 1.6f;                   // the lines break where readings are missing this long
    private static final int   ROWS        = 7;                      // grid rows, shared by both scales

    private static final int COL_VOLT = 0xFF3987E5;                  // voltage line, its scale and limits
    private static final int COL_AMP  = 0xFFD95926;                  // current line, its scale and limit
    private static final int COL_BACK = 0xFF1B1C20;                  // graph background, the same in every theme
    private static final int COL_GRID = 0xFF2C2D33;                  // grid lines
    private static final int COL_TEXT = 0xFFF0EEE9;                  // graph text
    private static final int COL_DIM  = 0xFF9A978F;                  // time axis text

    private static final int MODE_END = 0, MODE_MEASURE = 1, MODE_RENEW = 3; // SET_POWER_TEST's mode field

    /** One reading. */
    private static class Sample {                                     // one reading
        float t, v, a;                                                // seconds since the start, volts, amps
        int status;                                                   // 0 = no sensor, 1 = ok, 2 = over range
    }

    private final MainActivity Main;                                  // owning activity
    private final Handler timer = new Handler(Looper.getMainLooper()); // repaint/renew timer
    private final ArrayList<Sample> samples = new ArrayList<>();      // readings of this run, UI thread only
    private PopupWindow popup;                                        // the shown popup, null while closed
    private boolean running;                                          // true while readings are being taken
    private long start, lastSeen, lastSent;                           // run start, last reading, last command, elapsedRealtime ms
    private Sample vMin, vMax, aMax;                                  // extremes, null without a real reading
    private float aSum;                                               // sum of the real currents, for the average
    private int aCount;                                               // number of real readings
    private boolean over;                                             // the current went above the sensor's range
    private Graph graph;                                              // the graph view
    private TextView volts, amps, info, restart;                      // value lines, state line, restart button

    /**
     * Creates the popup helper, nothing is shown yet.
     *
     * @param main Owning activity.
     */
    public SupplyGraphPopup(MainActivity main) { Main = main; }      // stores the owning activity

    /**
     * Builds and shows the popup and starts a 2 minute run.
     *
     * @param anchor Any attached view - used only as the window token.
     * @returns void — displays the popup as a side effect.
     */
    public void show(View anchor) {                                   // opens the graph
        if (popup != null || anchor.getWindowToken() == null) return;  // already open, or the view is detached
        if (((Activity) Main).isFinishing() || Main.isDestroyed()) return; // activity is going away
        final float dp = Main.getResources().getDisplayMetrics().density; // density for dp-to-px conversions
        final int text = ThemeManager.getColor(Main, R.color.skbar_settings_title); // theme's text color
        final int pad = (int) (12 * dp);                               // common padding

        LinearLayout card = new LinearLayout(Main);                    // the card
        card.setOrientation(LinearLayout.VERTICAL);                    // stack everything
        card.setKeepScreenOn(true);                                    // a run takes 2 minutes
        GradientDrawable bg = new GradientDrawable();                  // card background
        bg.setColor(ThemeManager.getColor(Main, R.color.skbar_whole_settings)); // theme's card color
        bg.setCornerRadius(16 * dp);                                   // rounded like the other popups
        bg.setStroke((int) dp, ThemeManager.getColor(Main, R.color.skbar_track_color)); // thin border
        card.setBackground(bg);
        card.setClipToOutline(true);                                   // the header follows the rounded corners

        TextView header = label("SUPPLY", 13, text);                   // title
        header.setTypeface(null, Typeface.BOLD);
        header.setLetterSpacing(0.14f);
        header.setGravity(Gravity.CENTER);
        header.setPadding(0, pad, 0, pad);
        header.setBackgroundColor(ThemeManager.getColor(Main, R.color.tab_active_tint)); // same accent as the other popups
        card.addView(header);

        LinearLayout body = new LinearLayout(Main);                    // everything below the title
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(pad, pad, pad, pad);
        volts = label("", 12, text); volts.setTypeface(Typeface.MONOSPACE); body.addView(volts); // voltage values
        amps = label("", 12, text); amps.setTypeface(Typeface.MONOSPACE); body.addView(amps); // current values
        info = label("", 11, text); info.setAlpha(0.8f); info.setPadding(0, pad / 3, 0, pad / 2); body.addView(info); // what is going on
        graph = new Graph(Main);                                       // the graph
        body.addView(graph, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (int) (300 * dp)));

        LinearLayout row = new LinearLayout(Main);                     // both buttons
        row.setPadding(0, pad, 0, 0);
        restart = button("RESTART", text, dp); restart.setOnClickListener(v -> begin()); // new 2 minutes
        TextView close = button("CLOSE", text, dp); close.setOnClickListener(v -> close());
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f); // equal widths
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(half); half2.setMarginStart(pad / 2);
        row.addView(restart, half); row.addView(close, half2);
        body.addView(row);
        card.addView(body);

        int width = Math.min((int) (Main.getResources().getDisplayMetrics().widthPixels * 0.94f), (int) (560 * dp)); // almost the whole width, not wider on a tablet
        PopupWindow p = new PopupWindow(card, width, LinearLayout.LayoutParams.WRAP_CONTENT, true); // focusable, back closes it
        p.setOutsideTouchable(true);                                   // a tap outside closes it
        p.setBackgroundDrawable(new ColorDrawable(0));                 // the card has its own background
        p.setElevation(16 * dp);
        p.setOnDismissListener(this::ended);                           // every way of closing ends the run
        try {
            p.showAtLocation(anchor, Gravity.CENTER, 0, 0);            // centered
        } catch (WindowManager.BadTokenException e) {
            return;                                                    // activity finished meanwhile
        }
        popup = p;
        View root = card.getRootView();                                // holds the window's layout params
        WindowManager wm = (WindowManager) Main.getSystemService(Context.WINDOW_SERVICE);
        if (wm != null && root.getLayoutParams() instanceof WindowManager.LayoutParams) { // dim the app behind
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) root.getLayoutParams();
            lp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND; lp.dimAmount = 0.45f;
            wm.updateViewLayout(root, lp);
        }
        begin();                                                        // start measuring
    }

    /**
     * Closes the popup, no-op while it is closed.
     *
     * @returns void — the board goes back to its normal pace as a side effect.
     */
    public void close() { if (popup != null) popup.dismiss(); }        // ended() does the rest

    /**
     * Takes one reading, called for every TELEM_POWER_TEST frame.
     *
     * @param p The decoded frame.
     * @returns void — adds it to the graph as a side effect.
     */
    public void onSample(final ProtocolOpcodes.TelemPowerTestPayload p) { // takes one reading
        final long at = SystemClock.elapsedRealtime();                  // arrival time
        Main.runOnUiThread(() -> {                                      // frames arrive off the UI thread
            if (popup == null || !running || p.state == 0) return;       // closed, finished, or the board's goodbye
            Sample s = new Sample();
            s.t = (at - start) / 1000f; s.v = p.millivolts / 1000f; s.a = p.milliamps / 1000f; s.status = p.status;
            if (s.t < 0 || s.t > DURATION_S) return;                     // from before a restart, or past the end
            samples.add(s); lastSeen = at;
            if (s.status != 0) {                                         // zeros without a sensor are not a reading
                if (vMin == null || s.v < vMin.v) vMin = s;
                if (vMax == null || s.v > vMax.v) vMax = s;
                if (aMax == null || s.a > aMax.a) aMax = s;
                if (s.status == 2) over = true;
                aSum += s.a; aCount++;
            }
            paint();
        });
    }

    private void begin() {                                             // starts a new run
        samples.clear(); vMin = vMax = aMax = null; aSum = 0; aCount = 0; over = false;
        start = lastSeen = SystemClock.elapsedRealtime(); running = true;
        send(MODE_MEASURE);
        timer.removeCallbacks(tick); timer.postDelayed(tick, TICK_MS);
        paint();
    }

    private void ended() {                                             // the popup is gone
        if (running) send(MODE_END);
        running = false; popup = null; timer.removeCallbacks(tick);
    }

    private void send(int mode) {                                      // talks to the board
        lastSent = SystemClock.elapsedRealtime();
        Main.DATAs.sendPowerTest(mode);
    }

    private final Runnable tick = new Runnable() {                     // runs every 0.5 s during a run
        @Override public void run() {
            if (popup == null || !running) return;
            long now = SystemClock.elapsedRealtime();
            if (now - start >= DURATION_S * 1000L) { send(MODE_END); running = false; paint(); return; } // 2 minutes are over
            if (now - lastSent >= RENEW_MS) send(now - lastSeen > SILENT_MS ? MODE_MEASURE : MODE_RENEW); // silent: it may have restarted, ask again
            paint();
            timer.postDelayed(this, TICK_MS);
        }
    };

    private void paint() {                                             // writes the values and redraws the graph
        Sample last = samples.isEmpty() ? null : samples.get(samples.size() - 1);
        boolean silent = last == null || !running || SystemClock.elapsedRealtime() - lastSeen > SILENT_MS; // dashes, never the last value
        boolean zeros = last != null && vMin == null;                  // the board answers but has no sensor
        volts.setText(String.format(Locale.US, "Voltage %s V  min %s  max %s", silent ? "--.--" : num(last.v, 5),
                vMin != null ? num(vMin.v, 5) : zeros ? "00.00" : "--.--", vMax != null ? num(vMax.v, 5) : zeros ? "00.00" : "--.--"));
        amps.setText(String.format(Locale.US, "Current %s A  avg %s  max %s", silent ? " -.--" : (last.status == 2 ? ">" : " ") + num(last.a, 4),
                aCount > 0 ? " " + num(aSum / aCount, 4) : zeros ? " 0.00" : " -.--", aMax != null ? (over ? ">" : " ") + num(aMax.a, 4) : zeros ? " 0.00" : " -.--"));
        restart.setText(running ? "RESTART" : "START AGAIN");
        info.setText(state(silent, zeros));
        graph.invalidate();
    }

    private String state(boolean silent, boolean zeros) {              // one line that says what is going on
        if (running && samples.isEmpty() && SystemClock.elapsedRealtime() - start <= SILENT_MS) return "Connecting to the board...";
        if (running && silent) return "No answer from the board.";
        if (samples.isEmpty()) return "No answer from the board.";
        if (zeros) return "The board answers, but it gets no data from the power sensor.";
        String bad = over || aMax.a > LIMIT_A_MAX ? "Current went above " + num(LIMIT_A_MAX, 0) + " A."
                : vMin.v < LIMIT_V_MIN ? "Voltage dropped below " + num(LIMIT_V_MIN, 0) + " V."
                : vMax.v > LIMIT_V_MAX ? "Voltage went above " + num(LIMIT_V_MAX, 0) + " V." : null;
        if (bad != null) return "Outside the limits. " + bad;
        return running ? "Within the limits so far." : "Finished: stayed within the limits.";
    }

    private static String num(float v, int width) {                    // 2 decimals, padded with zeros to the given width
        return String.format(Locale.US, width > 0 ? "%0" + width + ".2f" : "%.2f", v);
    }

    private TextView label(String s, int sp, int color) {              // plain text view
        TextView t = new TextView(Main); t.setText(s); t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); return t;
    }

    private TextView button(String s, int color, float dp) {           // flat button in the popups' style
        TextView t = label(s, 12, color); t.setTypeface(null, Typeface.BOLD); t.setGravity(Gravity.CENTER);
        t.setPadding(0, (int) (12 * dp), 0, (int) (12 * dp));
        GradientDrawable g = new GradientDrawable(); g.setCornerRadius(10 * dp);
        g.setColor(ThemeManager.getColor(Main, R.color.tab_active_tint)); g.setStroke((int) dp, ThemeManager.getColor(Main, R.color.skbar_track_color));
        t.setBackground(g); return t;
    }

    /**
     * The graph itself. Same look as the one in LEDsTools (power-test.js).
     */
    private class Graph extends View {                                 // draws both lines, scales, limits and extremes
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);    // lines
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);    // text and fills
        private final float dp = getResources().getDisplayMetrics().density; // density
        private float x0, y0, w, h;                                    // plot area
        private float vLo, vStep, aStep;                               // scales, the current always starts at 0

        Graph(Context c) { super(c); }                                 // plain view

        @Override protected void onDraw(Canvas c) {                    // draws everything
            GradientDrawable back = new GradientDrawable(); back.setColor(COL_BACK); back.setCornerRadius(8 * dp);
            back.setBounds(0, 0, getWidth(), getHeight()); back.draw(c);
            ink.setTextSize(10 * dp);
            x0 = 34 * dp; y0 = 26 * dp; w = getWidth() - 64 * dp; h = getHeight() - 46 * dp;
            float lo = LIMIT_V_MIN, hi = LIMIT_V_MAX, top = LIMIT_A_MAX; // the scales always contain the limits
            for (Sample s : samples) { lo = Math.min(lo, s.v); hi = Math.max(hi, s.v); top = Math.max(top, s.a); }
            vStep = step(lo - 0.15f, hi + 0.15f); vLo = floor(lo - 0.15f, vStep); aStep = step(0, top * 1.05f);
            for (int i = 0; i <= ROWS; i++) {                          // grid and both scales
                float y = y0 + h - h * i / ROWS;
                line(c, x0, y, x0 + w, y, COL_GRID, 1, false);
                text(c, String.format(Locale.US, "%.1f", vLo + vStep * i), x0 - 5 * dp, y, Paint.Align.RIGHT, COL_VOLT, false);
                text(c, String.format(Locale.US, "%.1f", aStep * i), x0 + w + 5 * dp, y, Paint.Align.LEFT, COL_AMP, false);
            }
            for (int t = 0; t <= DURATION_S; t += 30)                   // time axis
                text(c, String.format(Locale.US, "%d:%02d", t / 60, t % 60), X(t), y0 + h + 11 * dp, Paint.Align.CENTER, COL_DIM, false);
            legend(c, x0, "Voltage, V (left)", COL_VOLT); legend(c, x0 + w / 2, "Current, A (right)", COL_AMP);

            line(c, x0, V(LIMIT_V_MAX), x0 + w, V(LIMIT_V_MAX), COL_VOLT, 1.2f, true); // limits
            line(c, x0, V(LIMIT_V_MIN), x0 + w, V(LIMIT_V_MIN), COL_VOLT, 1.2f, true);
            line(c, x0, A(LIMIT_A_MAX), x0 + w, A(LIMIT_A_MAX), COL_AMP, 1.2f, true);
            readings(c, true); readings(c, false);                      // lines
            text(c, "max 12.5 V", x0 + 4 * dp, V(LIMIT_V_MAX) - 8 * dp, Paint.Align.LEFT, COL_TEXT, true); // texts on top
            text(c, "min 11 V", x0 + 4 * dp, V(LIMIT_V_MIN) - 8 * dp, Paint.Align.LEFT, COL_TEXT, true);
            text(c, "max 3.2 A", x0 + w - 4 * dp, A(LIMIT_A_MAX) - 8 * dp, Paint.Align.RIGHT, COL_TEXT, true);
            if (vMin == null) return;                                   // no real reading, no extremes
            mark(c, vMax, V(vMax.v), COL_VOLT, num(vMax.v, 0) + " V", -1);
            mark(c, vMin, V(vMin.v), COL_VOLT, num(vMin.v, 0) + " V", 1);
            mark(c, aMax, A(aMax.a), COL_AMP, (over ? ">" : "") + num(aMax.a, 0) + " A", -1);
        }

        private float X(float t) { return x0 + w * t / DURATION_S; }    // time to x
        private float V(float v) { return y0 + h - h * (v - vLo) / (vStep * ROWS); } // volts to y
        private float A(float a) { return y0 + h - h * a / (aStep * ROWS); } // amps to y
        private float floor(float v, float step) { return Math.max(0, (float) Math.floor(v / step + 1e-4) * step); } // round start of a scale
        private float step(float lo, float hi) {                        // smallest round step that fits lo..hi in ROWS rows
            float[] steps = {0.5f, 1f, 2f, 2.5f};
            for (float s : steps) if (floor(lo, s) + s * ROWS >= hi) return s;
            return 5f;
        }

        private void line(Canvas c, float xa, float ya, float xb, float yb, int color, float width, boolean dashed) { // straight line
            pen.setStyle(Paint.Style.STROKE); pen.setColor(color); pen.setStrokeWidth(width * dp);
            pen.setPathEffect(dashed ? new DashPathEffect(new float[]{6 * dp, 4 * dp}, 0) : null);
            c.drawLine(xa, ya, xb, yb, pen);
        }

        private void readings(Canvas c, boolean volt) {                 // one reading line, broken where data is missing
            Path path = new Path(); float before = -100;
            for (Sample s : samples) {
                float y = volt ? V(s.v) : A(s.a);
                if (s.t - before > GAP_S) path.moveTo(X(s.t), y); else path.lineTo(X(s.t), y);
                before = s.t;
            }
            pen.setStyle(Paint.Style.STROKE); pen.setColor(volt ? COL_VOLT : COL_AMP); pen.setStrokeWidth(2 * dp); pen.setPathEffect(null);
            pen.setStrokeJoin(Paint.Join.ROUND); c.drawPath(path, pen);
        }

        private void mark(Canvas c, Sample s, float y, int color, String txt, int side) { // dot and value of one extreme; side: -1 above, 1 below
            float x = X(s.t); boolean right = x > x0 + w - 60 * dp;
            ink.setColor(COL_BACK); c.drawCircle(x, y, 5 * dp, ink);
            ink.setColor(color); c.drawCircle(x, y, 3.5f * dp, ink);
            text(c, txt, x + (right ? -7 : 7) * dp, y + side * 10 * dp, right ? Paint.Align.RIGHT : Paint.Align.LEFT, COL_TEXT, true);
        }

        private void legend(Canvas c, float x, String txt, int color) { // color sample and name
            line(c, x, 12 * dp, x + 14 * dp, 12 * dp, color, 2.5f, false);
            text(c, txt, x + 19 * dp, 12 * dp, Paint.Align.LEFT, COL_TEXT, false);
        }

        private void text(Canvas c, String s, float x, float y, Paint.Align align, int color, boolean patch) { // text centered on y, optionally on a patch of background
            if (patch) {
                float tw = ink.measureText(s), left = align == Paint.Align.RIGHT ? x - tw : x;
                ink.setColor(COL_BACK); c.drawRect(left - 2 * dp, y - 6 * dp, left + tw + 2 * dp, y + 6 * dp, ink);
            }
            ink.setColor(color); ink.setTextAlign(align); c.drawText(s, x, y - (ink.ascent() + ink.descent()) / 2, ink);
            ink.setTextAlign(Paint.Align.LEFT);
        }
    }
}

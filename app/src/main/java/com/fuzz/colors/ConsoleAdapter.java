package com.fuzz.colors;

// File: ConsoleAdapter.java
// Description: Term console + telnet pane backing store.
//              Renders the framed log envelope the Arduino now sends:
//
//                  '*' + level(1 hex) + source(2 hex) + seq(2 hex) + text
//
//              Level decides the gutter colour and whether the line survives the
//              filter row; source decides the tag; every [bracketed] token in the
//              text becomes a ChipSpan value pill. The firmware no longer sends
//              {#X} colour markup - that shorthand is still honoured, but only for
//              app-side lines produced by Main._Console().
//
//              Each line is parsed and spanned ONCE, at append time, and cached as
//              a Spannable; onBindViewHolder() only ever calls setText().
//
//              Two append paths, deliberately different:
//                  appendLog()   Term console. Self-notifies, honours the filter,
//                                returns the row to scroll to (-1 when hidden).
//                  appendLine()  Telnet panes. No filter, no notify - TelnetConsole
//                                keeps driving the notifications itself.
// Author: FuzzBC
// Date: 2026-08-27

import android.graphics.Typeface;                                       // Typeface.BOLD for section-divider spans
import android.text.SpannableStringBuilder;                            // mutable spanned string builder for rendered lines
import android.text.Spanned;                                            // SPAN_EXCLUSIVE_EXCLUSIVE flag constant
import android.text.style.ForegroundColorSpan;                         // text-colour span
import android.text.style.StyleSpan;                                    // bold/italic style span
import android.view.LayoutInflater;                                     // inflates the per-row layout
import android.view.View;                                               // base view type for the row/ViewHolder
import android.view.ViewGroup;                                          // parent group passed to onCreateViewHolder()
import android.widget.TextView;                                         // row child views (time/src/text)

import androidx.annotation.NonNull;                                     // nullability annotation for RecyclerView overrides
import androidx.recyclerview.widget.RecyclerView;                      // base adapter/ViewHolder classes

import java.text.SimpleDateFormat;                                      // arrival-clock formatter
import java.util.ArrayDeque;                                            // stack of open {#X} colour tags during stripping
import java.util.ArrayList;                                             // backing list for retained lines and chip ranges
import java.util.Date;                                                  // current time for the arrival clock
import java.util.HashMap;                                               // {#X} shorthand -> ARGB lookup table
import java.util.List;                                                  // generic list parameter/return types
import java.util.Locale;                                                // locale-fixed clock formatting
import java.util.Map;                                                   // {#X} shorthand -> ARGB lookup table type

public class ConsoleAdapter extends RecyclerView.Adapter<ConsoleAdapter.VH> {

    // --------------------------------------------------------
    // Wire envelope – mirrors DEF.h APP_LOG_* / APP_SRC_*
    // --------------------------------------------------------
    /** Envelope header chars after '*': level(1) + source(2) + seq(2). */
    static final int LOG_HDR = 5;                                       // number of header characters before the message body

    /** Severity codes – first hex digit of the envelope. */
    static final int LVL_ERR = 0, LVL_WRN = 1, LVL_INF = 2, LVL_DBG = 3, // standard wire severity levels
                     LVL_SEC = 4, LVL_GAP = 5;                          // synthetic section-divider and blank-spacer levels

    /** Synthetic level for app-side lines (never arrives over the wire). */
    static final int LVL_LOCAL = 6;                                     // used for lines the app itself generates, not the firmware

    /** Synthetic source for app-side lines – suppresses the tag. */
    static final int SRC_LOCAL = -1;                                    // out-of-range sentinel meaning "no source tag"

    /**
     * Source names, indexed by the envelope's 2-hex source id. Kept to four
     * characters so the tag column stays narrow on a phone - the widest tag
     * rendered is "[TASK]".
     */
    static final String[] SRC_NAMES = {                                // display names for each wire source id, index = source id
            "SYS", "NET", "RTC", "EE", "APP", "LED", "TV", "MOT",
            "LUX", "DIF", "RAW", "AMB", "BME", "TASK", "HB", "TEST"
    };

    // --------------------------------------------------------
    // Terminal palette – fixed, deliberately NOT theme-aware
    // --------------------------------------------------------
    /** Gutter bar colour per level (index = LVL_*). */
    private static final int[] LVL_GUTTER = {                           // left-edge gutter bar colour, indexed by LVL_*
            0xFFE24B4A, 0xFFEF9F27, 0xFF378ADD, 0xFF5F5E5A, 0xFF1D9E75, 0x00000000, 0xFF444441
    };

    /** Body text colour per level (index = LVL_*). */
    private static final int[] LVL_TEXT = {                             // message body text colour, indexed by LVL_*
            0xFFF09595, 0xFFFAC775, 0xFFB4B2A9, 0xFF888780, 0xFF5DCAA5, 0xFF000000, 0xFFB4B2A9
    };

    /** Dim colour for timestamps and structural punctuation. */
    private static final int C_MUTED = 0xFF5F5E5A;                     // shared dim grey for clocks/empty tags/dividers

    /** Tag colour per source id – neighbouring sources stay distinguishable. */
    private static final int[] SRC_TINT = {                             // [SRC] tag text colour, indexed by source id
            0xFF888780, 0xFF85B7EB, 0xFF9FE1CB, 0xFFC0DD97, 0xFF85B7EB, 0xFFF0997B,
            0xFF5DCAA5, 0xFFED93B1, 0xFFEF9F27, 0xFFAFA9EC, 0xFF85B7EB, 0xFFAFA9EC,
            0xFF9FE1CB, 0xFF888780, 0xFFF0997B, 0xFFEF9F27
    };

    /** Chip palette: {background, foreground} per value class. */
    private static final int[] CHIP_NUM  = {0xFF412402, 0xFFFAC775}; // 42, 3.5, -7
    private static final int[] CHIP_ON   = {0xFF173404, 0xFFC0DD97}; // ON, True, OK
    private static final int[] CHIP_OFF  = {0xFF501313, 0xFFF7C1C1}; // OFF, False, none
    private static final int[] CHIP_TEXT = {0xFF04342C, 0xFF9FE1CB}; // STATIC, IPs, times

    /** {#X} shorthand -> ARGB. Still used by app-side Main._Console() lines. */
    private static final Map<String, Integer> TAG_COLORS = new HashMap<>(); // populated once in the static initializer below
    static {
        TAG_COLORS.put("R", 0xFFFF0000);                                 // red
        TAG_COLORS.put("G", 0xFF00FF00);                                 // green
        TAG_COLORS.put("B", 0xFF057AFF);                                 // blue
        TAG_COLORS.put("Y", 0xFFFFFF00);                                 // yellow
        TAG_COLORS.put("C", 0xFF00FFFF);                                 // cyan
        TAG_COLORS.put("M", 0xFFFF00FF);                                 // magenta
        TAG_COLORS.put("O", 0xFFFFA500);                                 // orange
        TAG_COLORS.put("P", 0xFF800080);                                 // purple
        TAG_COLORS.put("W", 0xFFFFFFFF);                                 // white
        TAG_COLORS.put("K", 0xFF000000);                                 // black
    }

    /**
     * Hard cap on retained lines – bounds memory for long sessions.
     *
     * Raised from 500: a single expanded debug report now runs to several
     * hundred lines on its own (the EEPROM dump and the per-LED colour dumps
     * are the worst), so the old cap could evict the start of a report before
     * you had finished reading the end of it. Applies per adapter, so each
     * telnet pane gets its own allowance.
     */
    private static final int MAX_LINES = 1000;                        // maximum retained lines before the oldest is evicted

    /** Arrival-time stamp shown at the head of every log row. */
    private static final SimpleDateFormat CLOCK =                     // fixed-locale HH:mm:ss formatter for the arrival clock
            new SimpleDateFormat("HH:mm:ss", Locale.US);

    /**
     * Column widths in characters. Both columns are monospace and both strings
     * are space-padded to these widths here, so the row layout can measure them
     * with wrap_content and still line up perfectly - no em arithmetic, and no
     * dead space between the clock, the tag and the message.
     */
    private static final int COL_TIME = 8;   // "22:00:01"
    private static final int COL_SRC  = 6;   // widest tag rendered is "[TASK]"

    // --------------------------------------------------------
    // Model
    // --------------------------------------------------------
    /**
     * One console row, already split into its three columns:
     * clock, [source] tag and the message body.
     */
    private static final class Entry {
        final String       time;     // "22:00:01", empty for SEC/GAP rows
        final String       src;      // "[LED]", empty when there is no source
        final int          srcColor; // tag tint, ARGB
        final CharSequence msg;      // body, spanned + chipped at append time
        final int          level;    // LVL_*, drives the gutter colour

        /**
         * Constructs one pre-split console row.
         *
         * @param time Formatted arrival clock, or empty for SEC/GAP rows.
         * @param src Formatted "[SRC]" tag, or empty when there is no source.
         * @param srcColor Tag tint colour, ARGB.
         * @param msg Spanned, already-chipped message body.
         * @param level LVL_* code, drives the gutter colour.
         * @returns A new Entry instance (implicit, via the constructor).
         */
        Entry(String time, String src, int srcColor, CharSequence msg, int level) {
            this.time = time; this.src = src; this.srcColor = srcColor; // store the clock/tag/tint columns
            this.msg  = msg;  this.level = level;                        // store the message body and severity level
        }
    }

    /** Every line held, oldest first. */
    private final ArrayList<Entry> lines = new ArrayList<>();          // backing store for every retained row

    /** Row layout inflated per line – item_console_line by default. */
    private final int lineLayoutRes;                                    // layout resource id used to inflate each row

    /** Display density, handed to every ChipSpan. Resolved on first inflate. */
    private float density = 1f;                                        // defaults to 1.0 until onCreateViewHolder() resolves the real value

    // --------------------------------------------------------
    // Constructors
    // --------------------------------------------------------
    /** Default console adapter (Term tab look). */
    /**
     * Constructs an adapter using the default Term console row layout.
     *
     * @returns A new ConsoleAdapter instance (implicit, via the constructor).
     */
    ConsoleAdapter() {
        this(R.layout.item_console_line);                              // delegate to the custom-layout constructor with the default layout
    }

    /**
     * Adapter with a custom row layout – must contain a TextView with id
     * console_line_text (e.g. item_telnet_line for the telnet panes).
     *
     * @param lineLayoutRes Row layout resource.
     * @returns A new ConsoleAdapter instance (implicit, via the constructor).
     */
    ConsoleAdapter(int lineLayoutRes) {
        this.lineLayoutRes = lineLayoutRes;                             // remember which row layout to inflate for every line
    }

    // --------------------------------------------------------
    // Public API – Term console
    // --------------------------------------------------------
    /**
     * Appends one framed log line and notifies the RecyclerView itself.
     *
     * @param level   APP_LogLevel from the envelope, or LVL_LOCAL.
     * @param source  APP_LogSource from the envelope, or SRC_LOCAL.
     * @param tag     Prefix for app-side lines (e.g. "◄◄"); null for wire lines.
     * @param raw     Message body. {#X} shorthand honoured; [tokens] become chips.
     * @return Row index to scroll to, or -1 when the line is filtered out.
     */
    int appendLog(int level, int source, String tag, String raw) {
        lines.add(_build(level, source, tag, raw));                   // parse/span the line once and append it to the backing store

        if (lines.size() > MAX_LINES) {                                 // over the retention cap - evict the oldest line
            lines.remove(0);                                             // drop the oldest row
            notifyItemRemoved(0);                                        // tell the RecyclerView it's gone
        }

        int pos = lines.size() - 1;                                     // index of the just-appended row
        notifyItemInserted(pos);                                        // tell the RecyclerView about the new row
        return pos;                                                       // hand back the row to scroll to
    }

    // --------------------------------------------------------
    // Public API – telnet panes (unchanged contract)
    // --------------------------------------------------------
    /**
     * Appends one raw stream line with no envelope, tag or filtering.
     * Bracketed tokens still become chips - telnet output uses the same
     * [value] convention as the app log.
     *
     * @param rawMessage One full line, already CR/LF-stripped.
     * @return true if the oldest line was dropped to stay under MAX_LINES
     *         (caller should notifyItemRemoved(0) in that case).
     */
    boolean appendLine(String rawMessage) {
        lines.add(_build(LVL_LOCAL, SRC_LOCAL, null, rawMessage));    // parse/span the line as a plain local (untagged) row

        boolean trimmed = false;                                        // whether the oldest line had to be dropped
        if (lines.size() > MAX_LINES) {                                 // over the retention cap - evict the oldest line
            lines.remove(0);                                             // drop the oldest row
            trimmed = true;                                              // let the caller know it needs to notify the removal itself
        }
        return trimmed;                                                  // report whether an eviction happened
    }

    /** Wipes the console. */
    /**
     * Clears every retained line and notifies the RecyclerView of the full reset.
     *
     * @returns void.
     */
    void clear() {
        lines.clear();                                                   // drop every retained row
        notifyDataSetChanged();                                         // tell the RecyclerView the entire dataset changed
    }

    // --------------------------------------------------------
    // RecyclerView plumbing
    // --------------------------------------------------------
    /**
     * Reports the number of rows currently held.
     *
     * @returns The number of retained lines.
     */
    @Override
    public int getItemCount() {
        return lines.size();                                             // one row per retained line
    }

    /**
     * Inflates a new row view and resolves the display density for chip sizing.
     *
     * @param parent Parent ViewGroup the row will be attached to.
     * @param viewType Unused - this adapter has only one view type.
     * @returns A new ViewHolder wrapping the inflated row view.
     */
    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        density = parent.getResources().getDisplayMetrics().density; // resolve the real display density for ChipSpan sizing
        View v = LayoutInflater.from(parent.getContext())            // inflate this adapter's configured row layout
                .inflate(lineLayoutRes, parent, false);
        return new VH(v);                                                 // wrap the inflated view in a fresh ViewHolder
    }

    /**
     * Binds one retained line's columns into the row view's child views.
     *
     * @param holder ViewHolder to bind into.
     * @param position Index of the line to bind.
     * @returns void.
     */
    @Override
    public void onBindViewHolder(@NonNull VH holder, int position) {
        Entry e = lines.get(position);                                  // the line to render at this position
        holder.text.setText(e.msg);                                     // bind the (already spanned) message body

        // The telnet row layout has none of these - it is one plain column.
        if (holder.time != null) holder.time.setText(e.time);         // bind the arrival clock, if this layout has one
        if (holder.src  != null) {                                       // this layout has a source-tag column
            holder.src.setText(e.src);                                   // bind the tag text
            holder.src.setTextColor(e.srcColor);                        // bind the tag's tint colour
        }
        if (holder.gutter != null) {                                     // this layout has a gutter bar
            holder.gutter.setBackgroundColor(LVL_GUTTER[_clampLevel(e.level)]); // bind the gutter colour for this line's severity
        }
    }

    static final class VH extends RecyclerView.ViewHolder {
        final TextView time;   // null for item_telnet_line
        final TextView src;    // null for item_telnet_line
        final TextView text;
        final View     gutter; // null for item_telnet_line

        /**
         * Binds this ViewHolder's child views by id from the inflated row.
         *
         * @param itemView The inflated row view.
         * @returns A new VH instance (implicit, via the constructor).
         */
        VH(@NonNull View itemView) {
            super(itemView);                                              // let RecyclerView.ViewHolder store the item view
            time   = itemView.findViewById(R.id.console_line_time);   // resolve the clock column, if present in this layout
            src    = itemView.findViewById(R.id.console_line_src);    // resolve the tag column, if present in this layout
            text   = itemView.findViewById(R.id.console_line_text);   // resolve the message body view, always present
            gutter = itemView.findViewById(R.id.console_line_gutter); // resolve the gutter bar, if present in this layout
        }
    }

    // --------------------------------------------------------
    // Internals
    // --------------------------------------------------------
    /** Guards the palette lookups against a malformed envelope. */
    /**
     * Clamps a severity level into a valid palette-lookup index.
     *
     * @param level Raw level value, possibly out of range.
     * @returns `level` unchanged if valid, otherwise LVL_LOCAL.
     */
    private static int _clampLevel(int level) {
        return (level < 0 || level >= LVL_GUTTER.length) ? LVL_LOCAL : level; // fall back to LVL_LOCAL for any out-of-range value
    }

    /**
     * Splits one incoming line into its three columns.
     *
     * Layout is  <clock> [SRC] <message> ; SEC rows carry only a title and
     * GAP rows carry nothing, so both leave the first two columns empty and
     * stay visually aligned with the body text above them.
     *
     * @param level   LVL_* code.
     * @param source  Source id, or SRC_LOCAL for an app-side line.
     * @param tag     Prefix used in the tag column when there is no source.
     * @param raw     Message body; {#X} honoured, [tokens] become chips.
     */
    private Entry _build(int level, int source, String tag, String raw) {
        // GAP: blank spacer row.
        if (level == LVL_GAP) return new Entry("", "", C_MUTED, " ", level); // blank row with a single space as its body
        // (SEC below pads both columns with blanks so its title still starts
        //  on the message column, in line with the rows around it.)

        // SEC: divider heading - no clock, no tag, it labels what follows.
        if (level == LVL_SEC) {                                          // this is a section-divider row
            SpannableStringBuilder title = new SpannableStringBuilder(); // builder for the bolded, tinted title text
            title.append("── ").append(_plain(raw));         // prefix with a horizontal-rule glyph, then the plain title text
            title.setSpan(new ForegroundColorSpan(LVL_TEXT[LVL_SEC]), 0, title.length(), // tint the whole title
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            title.setSpan(new StyleSpan(Typeface.BOLD), 0, title.length(), // bold the whole title
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            return new Entry(_pad("", COL_TIME), _pad("", COL_SRC), C_MUTED, title, level); // blank clock/tag columns, keeping alignment
        }

        // Tag column: firmware source, else the caller's prefix, else nothing.
        String tagText;                                                   // resolved "[SRC]" or app-side prefix text
        int    tagColor;                                                  // resolved tag tint colour
        if (source >= 0 && source < SRC_NAMES.length) {                // a valid wire source id was given
            tagText  = "[" + SRC_NAMES[source] + "]";                  // format as "[NAME]"
            tagColor = SRC_TINT[source];                                 // use this source's fixed tint
        } else if (tag != null && !tag.isEmpty()) {                    // no wire source, but the caller supplied a prefix
            tagText  = _plain(tag).trim();                              // strip any markup from the prefix and trim whitespace
            tagColor = LVL_TEXT[_clampLevel(level)];                   // tint the prefix using this line's severity colour
        } else {                                                          // neither a wire source nor a caller prefix
            tagText  = "";                                               // no tag text at all
            tagColor = C_MUTED;                                         // colour is irrelevant with empty text, but keep it defined
        }

        SpannableStringBuilder body = new SpannableStringBuilder();   // builder for the message body's spanned text
        _appendSpanned(body, raw, LVL_TEXT[_clampLevel(level)]);      // parse markup/chips into the body, base-tinted by severity

        // Arrival clock - local time, the Arduino stamps nothing per line.
        return new Entry(_pad(CLOCK.format(new Date()), COL_TIME),   // pad the current local time to the clock column width
                         _pad(tagText, COL_SRC), tagColor, body, level); // pad the tag text to the tag column width
    }

    /**
     * Fits a column string to an exact character count: truncated if it is too
     * long, right-padded with spaces if too short.
     *
     * @param s      Column text.
     * @param width  Target width in characters.
     */
    private static String _pad(String s, int width) {
        if (s.length() >= width) return s.substring(0, width);        // already at or over width - truncate
        StringBuilder b = new StringBuilder(s);                        // builder to grow with trailing spaces
        while (b.length() < width) b.append(' ');                     // pad with spaces until the target width is reached
        return b.toString();                                             // return the exact-width column string
    }

    /** Strips {#X} markup and returns the plain text, discarding the spans. */
    /**
     * Strips {#X}/{##} markup from raw text, discarding the resulting colour spans.
     *
     * @param raw Text possibly containing {#X}/{##} markup.
     * @returns The plain text with all markup removed.
     */
    private static String _plain(String raw) {
        return _stripColorTags(raw, new ArrayList<>());               // strip markup, throwing away the collected spans
    }

    /**
     * Appends {@code raw} to {@code out}: {#X} shorthand becomes colour spans,
     * [bracketed] tokens become ChipSpans, everything else takes baseColor.
     */
    private void _appendSpanned(SpannableStringBuilder out, String raw, int baseColor) {
        List<int[]> nested = new ArrayList<>();          // {relStart, relEnd, colour}
        String plain = _stripColorTags(raw, nested);                  // strip {#X}/{##} markup, collecting its colour ranges

        int start = out.length();                                       // offset where this line's text begins in `out`
        out.append(plain);                                               // append the plain (markup-free) text
        out.setSpan(new ForegroundColorSpan(baseColor), start, out.length(), // tint the whole line with the base severity colour first
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        // Pass 1 - bracketed tokens. [x] is the firmware convention, {x} the
        // older app-side one; either way the brackets mark a value.
        List<int[]> chips = new ArrayList<>();          // {start, end} in plain
        int i = 0;                                                        // scan cursor into `plain`
        while (i < plain.length()) {                                    // find every bracketed run in the plain text
            int open = _nextOpen(plain, i);                             // next '[' or '{' at or after the cursor
            if (open < 0) break;                                        // no more bracketed runs
            char want  = (plain.charAt(open) == '[') ? ']' : '}';     // matching close bracket for this open bracket kind
            int  close = plain.indexOf(want, open + 1);                // find the matching close bracket
            if (close < 0) break;                                       // unterminated bracket - stop scanning
            chips.add(new int[]{open, close + 1});                    // record this bracketed run's [start,end) range
            i = close + 1;                                               // continue scanning after this run
        }

        // Pass 2 - a {#X} run with no brackets around it is a value too: that
        // markup only ever wrapped the thing worth reading. Promote it to a
        // chip unless a bracket already claimed those characters.
        for (int[] span : nested) {                                     // every {#X}-tagged range found while stripping markup
            if (_overlaps(chips, span[0], span[1])) {                 // a bracketed chip already covers these characters
                out.setSpan(new ForegroundColorSpan(span[2]), start + span[0], start + span[1], // just tint it, don't double-chip it
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {                                                      // no bracket claimed this range - promote it to its own chip
                chips.add(new int[]{span[0], span[1], span[2]});      // add it with its own tag colour attached
            }
        }

        for (int[] c : chips) {                                          // render every collected chip range
            String value = plain.substring(c[0], c[1]);                // the chip's raw text, brackets included
            if (value.length() > 1 && (value.charAt(0) == '[' || value.charAt(0) == '{')) { // strip the surrounding brackets, if present
                value = value.substring(1, value.length() - 1);
            }
            value = value.trim();                                       // trim any incidental whitespace inside the brackets
            if (value.isEmpty()) continue;                             // nothing meaningful left - skip this chip

            int[] pal = (c.length > 2) ? _chipPalette(c[2], value) : _chipColors(value); // promoted {#X} runs use their own tag colour as a hint
            out.setSpan(new ChipSpan(value, pal[0], pal[1], density), // render this range as a coloured pill
                    start + c[0], start + c[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    /** @return true if [from,to) touches any range already claimed as a chip. */
    private static boolean _overlaps(List<int[]> ranges, int from, int to) {
        for (int[] r : ranges) if (from < r[1] && to > r[0]) return true; // any half-open overlap counts as a touch
        return false;                                                     // no claimed range overlaps this one
    }

    /**
     * Palette for a promoted {#X} run. The author's own colour choice says what
     * the value meant, so honour it and fall back to the classifier otherwise.
     *
     * @param tagColor  ARGB the run was tagged with.
     * @param value     Run text, already trimmed.
     */
    private static int[] _chipPalette(int tagColor, String value) {
        if (tagColor == 0xFFFF0000) return CHIP_OFF;   // {#R}
        if (tagColor == 0xFF00FF00) return CHIP_ON;    // {#G}
        if (tagColor == 0xFFFFFF00 || tagColor == 0xFFFFA500) return CHIP_NUM; // {#Y} {#O}
        return _chipColors(value);                                       // no recognized author hint - fall back to value classification
    }

    /** @return index of the next '[' or '{' at or after from, else -1. */
    private static int _nextOpen(String s, int from) {
        int a = s.indexOf('[', from);                                   // next '[' at or after `from`, or -1
        int b = s.indexOf('{', from);                                   // next '{' at or after `from`, or -1
        if (a < 0) return b;                                             // no '[' found - use whatever '{' gave
        if (b < 0) return a;                                             // no '{' found - use whatever '[' gave
        return Math.min(a, b);                                           // both found - whichever comes first
    }

    /**
     * Classifies a chip value and returns its {background, foreground} pair.
     * An "r,g,b" triplet paints itself - the chip is filled with the actual
     * colour and the label flips to black or white for contrast.
     */
    private static int[] _chipColors(String v) {
        int[] rgb = _parseRgb(v);                                       // try parsing as an "r,g,b" triplet first
        if (rgb != null) {                                                // it was a valid colour triplet
            int bg   = 0xFF000000 | (rgb[0] << 16) | (rgb[1] << 8) | rgb[2]; // pack the triplet into an opaque ARGB colour
            int luma = (rgb[0] * 299 + rgb[1] * 587 + rgb[2] * 114) / 1000; // perceptual luma, for contrast decision
            return new int[]{bg, luma > 140 ? 0xFF111512 : 0xFFE8E8E4}; // bright background gets dark text, and vice versa
        }
        if (_isNumeric(v)) return CHIP_NUM;                             // plain numbers get the numeric palette

        if (v.equalsIgnoreCase("ON")   || v.equalsIgnoreCase("True")  // affirmative/positive-status values
         || v.equalsIgnoreCase("OK")   || v.equalsIgnoreCase("ACTIVE")) return CHIP_ON;

        if (v.equalsIgnoreCase("OFF")   || v.equalsIgnoreCase("False") // negative/failure-status values
         || v.equalsIgnoreCase("none")  || v.equalsIgnoreCase("UNKNOWN")
         || v.equalsIgnoreCase("NO_RESPONSE") || v.equalsIgnoreCase("NOT FOUND")
         || v.equalsIgnoreCase("ERROR") || v.equalsIgnoreCase("FAIL")
         || v.equalsIgnoreCase("LOST")  || v.equalsIgnoreCase("INVALID")) return CHIP_OFF;

        return CHIP_TEXT;                                                 // everything else (names, IPs, static labels) gets the plain text palette
    }

    /** @return true for plain integers/decimals, with optional sign. */
    private static boolean _isNumeric(String v) {
        boolean digit = false;                                           // whether at least one actual digit was seen
        for (int i = 0; i < v.length(); i++) {                         // scan every character
            char c = v.charAt(i);                                        // this character
            if (c >= '0' && c <= '9') { digit = true; continue; }     // a digit - keep scanning
            if (c == '.' || c == '-' || (c == ' ' && i > 0)) continue; // decimal point, sign, or embedded space - still allowed
            return false;                                                // any other character disqualifies this as numeric
        }
        return digit;                                                     // numeric only if at least one digit was actually present
    }

    /** @return {r,g,b} for an "r,g,b" triplet of 0-255 values, else null. */
    private static int[] _parseRgb(String v) {
        int c1 = v.indexOf(','), c2 = v.lastIndexOf(',');             // positions of the first and last commas
        if (c1 <= 0 || c2 <= c1 || c2 >= v.length() - 1) return null; // not shaped like "r,g,b" - reject
        try {                                                              // parsing the three numeric fields can throw
            int r = Integer.parseInt(v.substring(0, c1).trim());       // red channel
            int g = Integer.parseInt(v.substring(c1 + 1, c2).trim()); // green channel
            int b = Integer.parseInt(v.substring(c2 + 1).trim());     // blue channel
            if ((r | g | b) < 0 || r > 255 || g > 255 || b > 255) return null; // any channel out of the valid 0-255 range - reject
            return new int[]{r, g, b};                                  // successfully parsed triplet
        } catch (NumberFormatException e) {                            // one of the fields wasn't a valid integer
            return null;                                                  // not a valid RGB triplet
        }
    }

    /**
     * Strips {#X}/{##} shorthand out of raw, returning the plain text and
     * collecting the colour ranges (relative to that plain text) that were
     * tagged. Single left-to-right pass, no regex / HTML parsing.
     */
    private static String _stripColorTags(String raw, List<int[]> spansOut) {
        StringBuilder plain = new StringBuilder();                     // accumulates the markup-free text
        ArrayDeque<int[]> openStack = new ArrayDeque<>(); // {plainStartIdx, colour}
        int i = 0, n = raw.length();                                    // scan cursor and input length

        while (i < n) {                                                   // walk the raw text left to right
            int brace = raw.indexOf('{', i);                            // next '{' at or after the cursor
            if (brace < 0) { plain.append(raw, i, n); break; }         // no more braces - copy the remaining tail verbatim
            plain.append(raw, i, brace);                                // copy the plain text before this brace

            int close = raw.indexOf('}', brace);                       // matching close brace for this open brace
            if (close < 0) { plain.append(raw, brace, n); break; }    // unterminated brace - copy the rest verbatim, including the stray '{'

            String token = raw.substring(brace + 1, close); // e.g. "#R" or "##"
            if (token.equals("##")) {                                    // this is a close-colour marker
                if (!openStack.isEmpty()) {                             // there's an open tag to close
                    int[] open = openStack.pop();                       // the most recently opened tag
                    spansOut.add(new int[]{open[0], plain.length(), open[1]}); // record its final [start,end) range and colour
                }
                i = close + 1;                                            // continue scanning after this marker
            } else if (token.length() == 2 && token.charAt(0) == '#' // this is a recognized "{#X}" open-colour marker
                    && TAG_COLORS.containsKey(token.substring(1))) {
                openStack.push(new int[]{plain.length(), TAG_COLORS.get(token.substring(1))}); // remember where this colour run starts
                i = close + 1;                                            // continue scanning after this marker
            } else {
                // Not a colour tag - this brace is literal text, e.g. the older
                // "{{#G}ON{##}}" form. Keep it and rescan from the next char, or
                // the '{' gets eaten and its partner '}' is left stranded.
                plain.append('{');                                       // keep the literal brace character
                i = brace + 1;                                            // rescan starting right after it
            }
        }
        // Close any unterminated tags at end-of-string rather than dropping colour.
        while (!openStack.isEmpty()) {                                  // any tags left open when the input ended
            int[] open = openStack.pop();                               // the most recently opened tag
            spansOut.add(new int[]{open[0], plain.length(), open[1]}); // close it at the very end of the plain text
        }
        return plain.toString();                                         // the fully markup-stripped plain text
    }
}

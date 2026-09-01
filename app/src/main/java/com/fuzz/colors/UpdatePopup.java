package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

import android.app.Activity;                                          // used to check finishing/destroyed state before showing
import android.content.Context;                                       // Android context for resources/services
import android.graphics.Typeface;                                     // bold typeface for headers/labels
import android.graphics.drawable.ColorDrawable;                       // transparent PopupWindow background
import android.graphics.drawable.GradientDrawable;                    // rounded card/row/button backgrounds
import android.util.TypedValue;                                       // sp-unit text size helper
import android.view.Gravity;                                          // text alignment and popup placement
import android.view.MotionEvent;                                      // ACTION_OUTSIDE detection for the touch interceptor
import android.view.View;                                             // generic view type (dividers, anchor)
import android.view.WindowManager;                                    // BadTokenException handling and dim/touch-modal flags
import android.view.animation.DecelerateInterpolator;                 // entrance animation easing
import android.widget.FrameLayout;                                    // progress track/fill container
import android.widget.LinearLayout;                                   // vertical/horizontal layout containers
import android.widget.PopupWindow;                                    // the popup window itself
import android.widget.ScrollView;                                     // scrollable wrapper for release notes/changelog
import android.widget.TextView;                                       // header/body/button text views

import androidx.core.content.ContextCompat;                           // resolves color resources

/**
 * File:        UpdatePopup.java
 * Description: In-app update prompt + live download progress, styled to
 *              match the app's existing card language (see
 *              DiffuserUsagePopup/ParfumPopup: accent header bar on a
 *              rounded card, dimmed backdrop, centered, scale/fade
 *              entrance) instead of a stock system AlertDialog.
 *
 *              Two entry points:
 *                showAvailable(...) - "a new version is ready" prompt, Later/Update.
 *                showProgress(...)  - live percent/speed while downloading, with
 *                                     Cancel; returns a Handle the caller pushes
 *                                     progress updates into.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */
public class UpdatePopup {                                            // update-available prompt + live download progress card

    private static final int CARD_WIDTH_DP = 260;                    // fixed card width, dp
    private static final float DIM_AMOUNT = 0.5f;                    // backdrop dim amount behind the card

    private final Context ctx;                                        // owning context, used for resources/theming/services
    private PopupWindow popup;                                        // the currently shown popup instance, if any

    /**
     * Creates the popup helper bound to a context.
     *
     * @param ctx Android context used for resources, theming, and services.
     */
    public UpdatePopup(Context ctx) {                                // stores the owning context
        this.ctx = ctx;                                                // save context for later use
    }

    /** Live handle into a showing progress card, for the caller to push updates into. */
    public interface Handle {                                        // live handle into a showing progress card
        /** @param percent 0-100. downloaded/total in bytes, speedBps in bytes/sec (0 if unknown). */
        void setProgress(int percent, long downloaded, long total, double speedBps); // pushes a progress update
        void setStatus(String text);                                   // overrides the status line text
        void dismiss();                                                 // dismisses the progress card
    }

    // ========================================================
    //  Update available
    // ========================================================

    /**
     * Shows an "update available" prompt card with Later/Update Now
     * buttons and (when present) a scrollable release-notes list.
     *
     * @param anchor         Any attached view - used only as the window token.
     * @param displayVersion Version string to show in the headline.
     * @param releaseNotes   Release notes body, may be null/empty.
     * @param onUpdate       Fired if UPDATE NOW is tapped.
     * @returns void — displays the popup as a side effect.
     */
    public void showAvailable(View anchor, String displayVersion, String releaseNotes, Runnable onUpdate) { // shows update-available prompt card
        float dp = ctx.getResources().getDisplayMetrics().density;      // density for dp-to-px conversions
        LinearLayout card = _newCard(dp, "UPDATE AVAILABLE", ContextCompat.getColor(ctx, R.color.status_ready_yellow)); // shared card chrome, yellow accent

        LinearLayout body = _newBody(dp);                               // padded body container

        TextView big = new TextView(ctx);                               // "Version X.Y.Z" headline
        big.setText("Version " + displayVersion);                        // set the version headline text
        big.setTypeface(null, Typeface.BOLD);                            // bold headline
        big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);                // headline text size, sp
        big.setTextColor(_titleColor());                                 // theme-resolved title color
        big.setGravity(Gravity.CENTER);                                  // center headline text
        big.setPadding(0, 0, 0, (int) (4 * dp));                        // bottom padding before notes/subline
        body.addView(big);                                               // add headline to body

        // "What's new in this version" - the release notes for THIS version only
        // (see AGENTS.md / CHANGELOG.md), not the full history. Falls back to a
        // generic line if the release was published without a changelog entry.
        boolean hasNotes = releaseNotes != null && !releaseNotes.trim().isEmpty()
                && !releaseNotes.trim().toLowerCase(java.util.Locale.ROOT).startsWith("no changelog entry"); // real notes exist
        if (hasNotes) {                                                   // release has usable notes
            ScrollView scroll = new ScrollView(ctx);                     // height-capped scroll wrapper for notes
            LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, (int) (180 * dp)); // fixed-height scroll area
            scrollLp.setMargins(0, 0, 0, (int) (14 * dp));               // bottom margin before the button row
            scroll.setLayoutParams(scrollLp);                             // apply layout params

            LinearLayout notes = new LinearLayout(ctx);                  // vertical container for note lines
            notes.setOrientation(LinearLayout.VERTICAL);                 // stack note lines vertically
            for (String raw : releaseNotes.split("\n")) {                // walk every raw line of the notes
                String line = raw.trim();                                 // trim whitespace
                if (line.isEmpty()) continue;                             // skip blank lines
                if (line.startsWith("- ") || line.startsWith("* ")) {    // bullet-style line
                    notes.addView(_changelogLine("• " + line.substring(2).trim(), dp, false, true)); // render as a bullet
                } else {                                                   // plain text line
                    notes.addView(_changelogLine(line, dp, false, false)); // render as plain text
                }
            }
            scroll.addView(notes);                                       // place notes inside the scroll wrapper
            body.addView(scroll);                                        // add scroll wrapper to body
        } else {                                                          // no usable release notes
            TextView sub = new TextView(ctx);                            // generic fallback subline
            sub.setText("A new version is ready to download.");           // generic fallback text
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);             // subline text size, sp
            sub.setTextColor(_titleColor());                              // theme-resolved title color
            sub.setAlpha(0.75f);                                          // slightly muted subline
            sub.setGravity(Gravity.CENTER);                               // center subline text
            sub.setPadding(0, 0, 0, (int) (16 * dp));                    // bottom padding before the button row
            body.addView(sub);                                            // add subline to body
        }

        LinearLayout row = new LinearLayout(ctx);                       // horizontal Later/Update button row
        row.setOrientation(LinearLayout.HORIZONTAL);                    // lay buttons side by side
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        row.setLayoutParams(rowLp);                                      // apply layout params

        TextView later = _outlineButton(dp, "LATER");                   // outlined "LATER" button
        LinearLayout.LayoutParams laterLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f); // equal-share width
        laterLp.setMargins(0, 0, (int) (6 * dp), 0);                    // gap before the UPDATE button
        later.setLayoutParams(laterLp);                                  // apply layout params
        later.setOnClickListener(v -> dismiss());                        // tapping LATER just closes the popup
        row.addView(later);                                              // add LATER button to the row

        TextView update = _filledButton(dp, "UPDATE NOW", ContextCompat.getColor(ctx, R.color.status_ready_yellow)); // filled "UPDATE NOW" button
        LinearLayout.LayoutParams updateLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f); // equal-share width
        updateLp.setMargins((int) (6 * dp), 0, 0, 0);                   // gap after the LATER button
        update.setLayoutParams(updateLp);                                 // apply layout params
        update.setOnClickListener(v -> {                                  // tapping UPDATE NOW closes and fires the callback
            dismiss();                                                    // close this prompt
            if (onUpdate != null) onUpdate.run();                        // trigger the caller's update flow
        });
        row.addView(update);                                             // add UPDATE NOW button to the row

        body.addView(row);                                               // add button row to body
        card.addView(body);                                              // add body to card
        _show(anchor, card, dp);                                         // show the finished popup
    }

    // ========================================================
    //  Download progress
    // ========================================================

    /**
     * Shows a live download progress card and returns a handle the caller
     * pushes progress updates into.
     *
     * @param anchor         Any attached view - used only as the window token.
     * @param displayVersion Version string to show in the subtitle.
     * @param onCancel       Fired if CANCEL is tapped.
     * @returns A {@link Handle} for pushing progress/status updates into the card.
     */
    public Handle showProgress(View anchor, String displayVersion, Runnable onCancel) { // shows live download progress card
        float dp = ctx.getResources().getDisplayMetrics().density;      // density for dp-to-px conversions
        int accent = ContextCompat.getColor(ctx, R.color.status_on_green); // green "in progress" accent
        LinearLayout card = _newCard(dp, "DOWNLOADING UPDATE", accent); // shared card chrome, green accent

        LinearLayout body = _newBody(dp);                               // padded body container

        TextView title = new TextView(ctx);                             // "Version X.Y.Z" subtitle
        title.setText("Version " + displayVersion);                      // set the version subtitle text
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);              // subtitle text size, sp
        title.setTextColor(_titleColor());                               // theme-resolved title color
        title.setAlpha(0.75f);                                            // slightly muted subtitle
        title.setGravity(Gravity.CENTER);                                 // center subtitle text
        title.setPadding(0, 0, 0, (int) (12 * dp));                     // bottom padding before the percent readout
        body.addView(title);                                              // add subtitle to body

        TextView percentTv = new TextView(ctx);                         // large percent readout
        percentTv.setText("0%");                                          // initial percent text
        percentTv.setTypeface(null, Typeface.BOLD);                      // bold percent text
        percentTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);          // large percent text size, sp
        percentTv.setTextColor(accent);                                   // accent-colored percent text
        percentTv.setGravity(Gravity.CENTER);                             // center percent text
        body.addView(percentTv);                                          // add percent readout to body

        // Track + fill, same left-anchored scaleX technique as the refill-hold
        // button elsewhere in the app - full control over styling, no
        // ProgressBar theming to fight with.
        FrameLayout track = new FrameLayout(ctx);                       // progress bar track container
        GradientDrawable trackBg = new GradientDrawable();               // track background drawable
        trackBg.setColor(_rowFill());                                    // lifted surface fill for the track
        trackBg.setCornerRadius(8 * dp);                                  // rounded track corners
        track.setBackground(trackBg);                                    // apply track background
        track.setClipToOutline(true);                                    // clip the fill overlay to rounded corners
        LinearLayout.LayoutParams trackLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (10 * dp)); // full width, fixed thin height
        trackLp.setMargins(0, (int) (10 * dp), 0, (int) (10 * dp));     // vertical spacing around the track
        track.setLayoutParams(trackLp);                                  // apply layout params

        View fill = new View(ctx);                                       // the growing progress fill overlay
        fill.setBackgroundColor(accent);                                  // accent-colored fill
        fill.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)); // fills the whole track
        fill.setPivotX(0f);                                                // scale grows from the left edge
        fill.setScaleX(0f);                                                // starts fully collapsed (0% progress)
        track.addView(fill);                                              // add fill overlay to the track
        body.addView(track);                                              // add track to body

        TextView statusTv = new TextView(ctx);                          // status line (bytes/speed or custom text)
        statusTv.setText("Starting...");                                  // initial status text
        statusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);           // status text size, sp
        statusTv.setTextColor(_titleColor());                             // theme-resolved title color
        statusTv.setAlpha(0.7f);                                          // slightly muted status text
        statusTv.setGravity(Gravity.CENTER);                              // center status text
        statusTv.setPadding(0, 0, 0, (int) (14 * dp));                  // bottom padding before the cancel button
        body.addView(statusTv);                                          // add status line to body

        TextView cancel = _outlineButton(dp, "CANCEL");                 // outlined "CANCEL" button
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        cancel.setLayoutParams(cancelLp);                                 // apply layout params
        final boolean[] cancelled = {false};                             // tracks whether cancel was tapped, for the handle
        cancel.setOnClickListener(v -> {                                  // tapping CANCEL aborts the download
            cancelled[0] = true;                                          // mark as cancelled so the handle ignores late updates
            if (onCancel != null) onCancel.run();                        // notify the caller
            dismiss();                                                    // close the progress card
        });
        body.addView(cancel);                                             // add CANCEL button to body

        card.addView(body);                                               // add body to card
        _show(anchor, card, dp);                                          // show the finished popup

        return new Handle() {                                            // handle wired to this specific card's views
            /**
             * Pushes a progress update into the card, ignored once
             * cancelled.
             *
             * @param percent   0-100 progress percent.
             * @param downloaded Bytes downloaded so far.
             * @param total     Total expected bytes.
             * @param speedBps  Current speed, bytes/sec (0 if unknown).
             * @returns void — updates the card's percent/fill/status text.
             */
            @Override
            public void setProgress(int percent, long downloaded, long total, double speedBps) { // pushes one progress update
                if (cancelled[0]) return;                                  // ignore updates after cancellation
                int p = Math.max(0, Math.min(100, percent));              // clamp percent into [0,100]
                percentTv.setText(p + "%");                                // update the percent readout
                fill.setScaleX(p / 100f);                                  // grow the fill overlay to match
                String sizeText = total > 0
                        ? (_fmtBytes(downloaded) + " / " + _fmtBytes(total))
                        : _fmtBytes(downloaded);                           // "downloaded / total" or just "downloaded" if total unknown
                String speedText = speedBps > 0 ? (" · " + _fmtBytes((long) speedBps) + "/s") : ""; // append speed if known
                statusTv.setText(sizeText + speedText);                    // update the status line
            }

            /**
             * Overrides the status line text, ignored once cancelled.
             *
             * @param text New status line text.
             * @returns void — updates {@code statusTv} as a side effect.
             */
            @Override
            public void setStatus(String text) {                        // overrides status text
                if (!cancelled[0]) statusTv.setText(text);                // ignore updates after cancellation
            }

            /**
             * Dismisses the progress card.
             *
             * @returns void — delegates to the outer {@code dismiss()}.
             */
            @Override
            public void dismiss() {                                     // dismisses via the outer popup instance
                UpdatePopup.this.dismiss();                               // delegate to the outer class's dismiss()
            }
        };
    }

    // ========================================================
    //  What's new / changelog
    // ========================================================

    /**
     * Shows the bundled CHANGELOG.md (see AGENTS.md) in a scrollable card
     * - "## 1.XXX" lines render as version headings, "- " lines as
     * bullets, everything else as plain text. Deliberately simple - the
     * changelog itself is written in plain prose, not full markdown.
     *
     * @param anchor   Any attached view - used only as the window token.
     * @param markdown The changelog content, may be null/empty.
     * @returns void — displays the popup as a side effect.
     */
    public void showChangelog(View anchor, String markdown) {        // shows scrollable changelog card
        float dp = ctx.getResources().getDisplayMetrics().density;      // density for dp-to-px conversions
        int accent = ThemeManager.getColor(ctx, R.color.tab_active_tint); // theme-resolved header accent
        LinearLayout card = _newCard(dp, "WHAT'S NEW", accent);         // shared card chrome, themed accent

        ScrollView scroll = new ScrollView(ctx);                        // height-capped scroll wrapper for the changelog
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (320 * dp)); // fixed-height scroll area
        scroll.setLayoutParams(scrollLp);                                 // apply layout params

        LinearLayout body = _newBody(dp);                               // padded body container
        body.setPadding((int) (16 * dp), (int) (12 * dp), (int) (16 * dp), (int) (4 * dp)); // tighter bottom padding (footer follows)

        if (markdown == null || markdown.trim().isEmpty()) {            // no changelog content available
            body.addView(_changelogLine("No changelog available yet.", dp, false, false)); // fallback message
        } else {                                                          // real changelog content
            for (String raw : markdown.split("\n")) {                    // walk every raw line
                String line = raw.trim();                                 // trim whitespace
                if (line.isEmpty()) continue;                             // skip blank lines
                if (line.startsWith("## ")) {                             // version heading line
                    body.addView(_changelogLine(line.substring(3).trim(), dp, true, false)); // render as a heading
                } else if (line.startsWith("#")) {
                    continue; // top-level "# Changelog" title / stray headings - skip
                } else if (line.startsWith("- ") || line.startsWith("* ")) { // bullet-style line
                    body.addView(_changelogLine("• " + line.substring(2).trim(), dp, false, true)); // render as a bullet
                } else {                                                    // plain text line
                    body.addView(_changelogLine(line, dp, false, false)); // render as plain text
                }
            }
        }
        scroll.addView(body);                                            // place body inside the scroll wrapper
        card.addView(scroll);                                            // add scroll wrapper to card

        LinearLayout footer = _newBody(dp);                             // separate padded footer container
        footer.setPadding((int) (16 * dp), 0, (int) (16 * dp), (int) (16 * dp)); // footer-only padding
        TextView close = _outlineButton(dp, "CLOSE");                   // outlined "CLOSE" button
        close.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)); // full width, wrap height
        close.setOnClickListener(v -> dismiss());                        // tapping CLOSE dismisses the popup
        footer.addView(close);                                           // add CLOSE button to footer
        card.addView(footer);                                            // add footer to card

        _show(anchor, card, dp);                                         // show the finished popup
    }

    /**
     * Builds one changelog heading/bullet/plain line.
     *
     * @param text      Line text to render.
     * @param dp        Display density.
     * @param isHeading True to render as a bold version heading.
     * @param isBullet  True to render as an indented bullet line.
     * @returns The built line view.
     */
    private TextView _changelogLine(String text, float dp, boolean isHeading, boolean isBullet) { // builds one changelog heading/bullet/plain line
        TextView tv = new TextView(ctx);                                // this line's text view
        tv.setText(text);                                                 // set the line text
        tv.setTextColor(_titleColor());                                  // theme-resolved title color
        if (isHeading) {                                                  // version heading style
            tv.setTypeface(null, Typeface.BOLD);                          // bold heading
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);              // heading text size, sp
            tv.setAllCaps(true);                                          // uppercase heading
            tv.setLetterSpacing(0.06f);                                  // slight letter spacing
            tv.setPadding(0, (int) (10 * dp), 0, (int) (4 * dp));       // vertical spacing around heading
        } else {                                                          // bullet or plain text style
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);              // body text size, sp
            tv.setAlpha(isBullet ? 0.85f : 0.7f);                        // bullets slightly more prominent than plain text
            tv.setPadding(isBullet ? (int) (4 * dp) : 0, (int) (2 * dp), 0, (int) (2 * dp)); // bullet indent, small vertical spacing
        }
        return tv;                                                        // return the finished line view
    }

    /**
     * Dismisses the popup if it is currently showing.
     *
     * @returns void — hides the popup as a side effect.
     */
    public void dismiss() {                                           // dismisses the popup
        if (popup != null && popup.isShowing()) popup.dismiss();       // only dismiss an actually-showing popup
        popup = null;                                                   // release the reference either way
    }

    // ========================================================
    //  Shared card chrome
    // ========================================================

    /**
     * Builds the shared header+card chrome used by every UpdatePopup
     * variant.
     *
     * @param dp         Display density.
     * @param headerText Header title text.
     * @param accent     Underline strip accent color.
     * @returns The card container, with header and underline already added.
     */
    private LinearLayout _newCard(float dp, String headerText, int accent) { // builds shared header+card chrome
        LinearLayout card = new LinearLayout(ctx);                       // root vertical card container
        card.setOrientation(LinearLayout.VERTICAL);                      // stack header/bar/content vertically

        TextView header = new TextView(ctx);                             // accent header bar text view
        header.setText(headerText);                                       // set the header title
        header.setAllCaps(true);                                          // force uppercase display
        header.setLetterSpacing(0.14f);                                   // wide letter spacing for header style
        header.setTypeface(null, Typeface.BOLD);                          // bold header text
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);              // header text size, sp
        header.setTextColor(_titleColor());                               // theme-resolved title color
        header.setGravity(Gravity.CENTER);                                // center header text
        header.setPadding(0, (int) (12 * dp), 0, (int) (12 * dp));       // vertical padding around header text
        GradientDrawable headerBg = new GradientDrawable();               // rounded-top header background
        headerBg.setColor(ThemeManager.getColor(ctx, R.color.tab_active_tint)); // fill with theme wash accent
        float r = 16 * dp;                                                 // corner radius in px
        headerBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});     // round only the top two corners
        header.setBackground(headerBg);                                   // apply header background
        card.addView(header);                                             // add header to card

        View bar = new View(ctx);                                         // thin underline strip below the header
        bar.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (int) (2 * dp))); // full width, 2dp tall
        bar.setBackgroundColor(accent);                                    // caller-supplied accent color
        card.addView(bar);                                                 // add underline to card

        GradientDrawable cardBg = new GradientDrawable();                 // rounded card background
        cardBg.setColor(ThemeManager.getColor(ctx, R.color.skbar_whole_settings)); // theme-resolved card fill
        cardBg.setCornerRadius(16 * dp);                                   // uniform rounded corners
        cardBg.setStroke((int) dp, ThemeManager.getColor(ctx, R.color.stroke_line_color)); // thin themed border
        card.setBackground(cardBg);                                       // apply card background
        card.setClipToOutline(true);                                      // clip content to the rounded outline
        return card;                                                       // return the card with header+underline already added
    }

    /**
     * Builds a padded vertical body container.
     *
     * @param dp Display density.
     * @returns The built body container.
     */
    private LinearLayout _newBody(float dp) {                        // builds a padded vertical body container
        LinearLayout body = new LinearLayout(ctx);                       // body container
        body.setOrientation(LinearLayout.VERTICAL);                      // stack children vertically
        body.setPadding((int) (16 * dp), (int) (16 * dp), (int) (16 * dp), (int) (16 * dp)); // uniform padding on all sides
        return body;                                                      // return the finished body container
    }

    /**
     * Builds an outlined action button.
     *
     * @param dp   Display density.
     * @param text Button label text.
     * @returns The built, clickable button.
     */
    private TextView _outlineButton(float dp, String text) {        // builds an outlined action button
        TextView btn = new TextView(ctx);                                // the button's text view
        btn.setText(text);                                                 // set the button label
        btn.setAllCaps(true);                                             // force uppercase display
        btn.setLetterSpacing(0.06f);                                      // slight letter spacing for button style
        btn.setTypeface(null, Typeface.BOLD);                             // bold button label
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);                 // button text size, sp
        btn.setTextColor(_titleColor());                                  // theme-resolved title color
        btn.setGravity(Gravity.CENTER);                                   // center button label
        btn.setPadding((int) (12 * dp), (int) (10 * dp), (int) (12 * dp), (int) (10 * dp)); // button inner padding
        btn.setClickable(true);                                           // make button tappable
        btn.setFocusable(true);                                           // allow button to receive focus
        GradientDrawable bg = new GradientDrawable();                     // outlined button background
        bg.setColor(_rowFill());                                          // lifted surface fill
        bg.setCornerRadius(10 * dp);                                       // rounded button corners
        bg.setStroke((int) dp, ThemeManager.getColor(ctx, R.color.stroke_line_color)); // thin themed border
        btn.setBackground(bg);                                            // apply the outlined background
        return btn;                                                        // return the finished button
    }

    /**
     * Builds a filled accent action button.
     *
     * @param dp     Display density.
     * @param text   Button label text.
     * @param accent Fill color.
     * @returns The built, clickable button.
     */
    private TextView _filledButton(float dp, String text, int accent) { // builds a filled accent action button
        TextView btn = new TextView(ctx);                                // the button's text view
        btn.setText(text);                                                 // set the button label
        btn.setAllCaps(true);                                             // force uppercase display
        btn.setLetterSpacing(0.06f);                                      // slight letter spacing for button style
        btn.setTypeface(null, Typeface.BOLD);                             // bold button label
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);                 // button text size, sp
        btn.setTextColor(ContextCompat.getColor(ctx, R.color.update_filled_btn_text)); // ink that reads on the filled accent
        btn.setGravity(Gravity.CENTER);                                   // center button label
        btn.setPadding((int) (12 * dp), (int) (10 * dp), (int) (12 * dp), (int) (10 * dp)); // button inner padding
        btn.setClickable(true);                                           // make button tappable
        btn.setFocusable(true);                                           // allow button to receive focus
        GradientDrawable bg = new GradientDrawable();                     // filled button background
        bg.setColor(accent);                                              // solid caller-supplied accent fill
        bg.setCornerRadius(10 * dp);                                       // rounded button corners
        btn.setBackground(bg);                                            // apply the filled background
        return btn;                                                        // return the finished button
    }

    /**
     * Shows the popup, dims the backdrop, blocks outside touches, and
     * plays the entrance animation.
     *
     * @param anchor Any attached view - used only as the window token.
     * @param card   The fully-built card to show.
     * @param dp     Display density.
     * @returns void — displays the popup as a side effect.
     */
    private void _show(View anchor, LinearLayout card, float dp) {  // shows popup, dims, blocks outside touch
        // Guards against WindowManager.BadTokenException if the anchor's
        // activity finished (or the view detached) before this ran - see
        // ColorWheelPopup.show() for the full explanation.
        if (anchor.getWindowToken() == null) return;                    // anchor is detached, can't show safely
        if (ctx instanceof Activity) {                                   // context is an Activity, can check lifecycle state
            Activity act = (Activity) ctx;                               // cast for lifecycle checks
            if (act.isFinishing() || act.isDestroyed()) return;          // activity is going away, don't show
        }

        int widthPx = (int) (CARD_WIDTH_DP * dp);                        // fixed card width in px
        popup = new PopupWindow(card, widthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true); // build focusable popup around the card
        popup.setOutsideTouchable(false); // update prompts shouldn't dismiss on a stray tap
        // Belt-and-suspenders on top of setOutsideTouchable(false)/
        // _blockOutsideTouches() below: PopupWindow.setTouchInterceptor()
        // is the one mechanism Android guarantees runs before any of the
        // window's own default outside-touch handling, so swallowing
        // ACTION_OUTSIDE here is the most reliable way to guarantee this
        // never self-dismisses on a stray tap, regardless of OEM quirks.
        popup.setTouchInterceptor((v, event) -> event.getActionMasked() == MotionEvent.ACTION_OUTSIDE); // swallow outside taps entirely
        popup.setFocusable(true);                                         // popup can receive focus/back-press
        popup.setBackgroundDrawable(new ColorDrawable(0));                // transparent popup background (card supplies its own)
        popup.setElevation(16 * dp);                                      // shadow elevation for the popup
        try {
            popup.showAtLocation(anchor, Gravity.CENTER, 0, 0);          // show dead-center over the anchor's window
        } catch (WindowManager.BadTokenException e) {
            return; // activity finished in the gap between the checks above and here
        }
        _dimBehind(popup);                                                // dim the window behind the popup
        _blockOutsideTouches(popup);                                      // make the card the only touchable element
        _animateIn(card);                                                 // play scale/fade entrance animation
    }

    /**
     * Dims the window behind the popup.
     *
     * @param p Popup whose host window should be dimmed.
     * @returns void — updates the popup's window layout params as a side effect.
     */
    private void _dimBehind(PopupWindow p) {                            // dims window behind popup
        View root = p.getContentView().getRootView();                    // popup's root view, holds the window layout params
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE); // system window manager service
        if (wm == null || !(root.getLayoutParams() instanceof WindowManager.LayoutParams)) return; // can't dim without a real window
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) root.getLayoutParams(); // cast to window layout params
        lp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;          // enable dim-behind flag
        lp.dimAmount = DIM_AMOUNT;                                        // set dim strength
        wm.updateViewLayout(root, lp);                                    // apply updated layout params
    }

    /**
     * setOutsideTouchable(false) above only promises the popup won't
     * dismiss on a stray outside tap - it doesn't reliably stop that tap
     * from reaching (and operating) whatever's underneath, since
     * PopupWindow only clears FLAG_NOT_TOUCH_MODAL on its own when
     * outsideTouchable and touchable are both true. Clearing the flag
     * directly here guarantees the card is the only thing touchable while
     * it's up - important for showProgress() in particular, where a
     * background tap reaching the LED grid or SET tab mid-download would
     * be a genuinely confusing thing to allow.
     *
     * @param p Popup whose window should become touch-modal.
     * @returns void — clears the not-touch-modal flag as a side effect.
     */
    private void _blockOutsideTouches(PopupWindow p) {                  // clears not-touch-modal flag so card is exclusive
        View root = p.getContentView().getRootView();                    // popup's root view, holds the window layout params
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE); // system window manager service
        if (wm == null || !(root.getLayoutParams() instanceof WindowManager.LayoutParams)) return; // can't adjust without a real window
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) root.getLayoutParams(); // cast to window layout params
        lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;    // clear the flag, making the card touch-exclusive
        wm.updateViewLayout(root, lp);                                    // apply updated layout params
    }

    /**
     * Plays a scale + fade entrance animation on the card.
     *
     * @param card The card view to animate in.
     * @returns void — starts an animation as a side effect.
     */
    private void _animateIn(View card) {                                // scale/fade entrance animation
        card.setScaleX(0.88f);                                           // start slightly shrunk horizontally
        card.setScaleY(0.88f);                                           // start slightly shrunk vertically
        card.setAlpha(0f);                                                // start fully transparent
        card.animate().scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(160).setInterpolator(new DecelerateInterpolator()).start(); // animate to full size/opacity, decelerating
    }

    /**
     * Resolves the themed title text color.
     *
     * @returns The theme-resolved title color.
     */
    private int _titleColor() {                                        // resolves themed title text color
        return ThemeManager.getColor(ctx, R.color.skbar_settings_title); // theme-resolved title color
    }

    /**
     * Resolves the themed lifted-row fill color.
     *
     * @returns The theme-resolved row fill color.
     */
    private int _rowFill() {                                           // resolves lifted row fill color
        int base = ThemeManager.getColor(ctx, R.color.skbar_whole_settings); // base theme-resolved card color
        return _blend(base, ThemeManager.getColor(ctx, R.color.color_pure_white), 0.07f); // lighten slightly for a lifted look
    }

    /**
     * Linearly blends two ARGB colors.
     *
     * @param a Start color.
     * @param b Target color.
     * @param t Blend factor, 0 returns {@code a}, 1 returns {@code b}.
     * @returns The blended ARGB color.
     */
    private int _blend(int a, int b, float t) {                        // linear ARGB blend
        int aA = (a >> 24) & 0xFF, aR = (a >> 16) & 0xFF, aG = (a >> 8) & 0xFF, aB = a & 0xFF; // decompose color a's channels
        int bA = (b >> 24) & 0xFF, bR = (b >> 16) & 0xFF, bG = (b >> 8) & 0xFF, bB = b & 0xFF; // decompose color b's channels
        return ((int) (aA + (bA - aA) * t) << 24)                        // blended alpha channel
                | ((int) (aR + (bR - aR) * t) << 16)                     // blended red channel
                | ((int) (aG + (bG - aG) * t) << 8)                      // blended green channel
                | (int) (aB + (bB - aB) * t);                            // blended blue channel
    }

    /**
     * Formats a byte count as B/KB/MB.
     *
     * @param bytes Byte count to format.
     * @returns The formatted size string.
     */
    private String _fmtBytes(long bytes) {                             // formats byte count as B/KB/MB
        if (bytes < 1024) return bytes + " B";                           // under 1KB: raw bytes
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0); // under 1MB: whole KB
        return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0)); // 1MB and up: one decimal MB
    }
}

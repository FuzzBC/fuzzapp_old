package com.fuzz.colors;                                              // shared package for all FuZz app screens/managers

/**
 * File:        BackgroundPopup.java
 * Description: Vertical GIF background selector. Replaces the horizontal
 *              filmstrip that used to live inline in the settings page.
 *              Same source of truth (MainActivity.bgImageList, filled by
 *              _LoadBackgroundImages()), same apply path
 *              (_SetBackgroundImage), but presented as a scrolling vertical
 *              list where the file name is readable next to its thumbnail.
 *              The list is rebuilt on every open, so a folder re-pick is
 *              reflected without any separate refresh call. Card styling
 *              deliberately mirrors TestModePopup: accent header, title
 *              underline, lifted rows - the two popups are siblings and
 *              should read as one family.
 * Author:      FuzzBC
 * Date:        2026-08-23
 */

import android.content.Context;                                       // Android context for resources/services
import android.graphics.Bitmap;                                       // decoded thumbnail bitmap type
import android.graphics.BitmapFactory;                                // decodes GIF first-frame thumbnails
import android.os.Handler;                                            // posts decoded bitmaps back to the UI thread
import android.os.Looper;                                             // main-thread looper for the UI handler
import android.graphics.Typeface;                                     // bold typeface for headers/labels
import android.graphics.drawable.ColorDrawable;                       // transparent PopupWindow background
import android.graphics.drawable.GradientDrawable;                    // rounded card/row/thumb backgrounds
import android.graphics.drawable.RippleDrawable;                      // tap ripple on rows and the footer action
import android.content.res.ColorStateList;                            // ripple tint color state list
import android.util.TypedValue;                                       // sp-unit text size helper
import android.view.Gravity;                                          // text alignment and popup placement
import android.view.View;                                             // generic view type (dividers, anchor)
import android.view.ViewGroup;                                        // layout params type for the scroll cap
import android.view.WindowManager;                                    // BadTokenException handling and dim-behind flag
import android.view.animation.DecelerateInterpolator;                 // entrance animation easing
import android.widget.FrameLayout;                                    // thumbnail container
import android.widget.LinearLayout;                                   // vertical layout containers
import android.widget.PopupWindow;                                    // the popup window itself
import android.widget.ScrollView;                                     // scrollable wrapper for the GIF list
import android.widget.TextView;                                       // header/label/empty-state text views

import androidx.documentfile.provider.DocumentFile;                   // SAF document handle for each GIF file

import java.io.InputStream;                                           // stream used to decode thumbnails
import java.util.List;                                                 // list type for the GIF file list
import java.util.concurrent.ExecutorService;                          // background thumbnail decode pool
import java.util.concurrent.Executors;                                 // factory for the decode pool
import android.util.LruCache;                                         // in-memory thumbnail cache

public class BackgroundPopup {                                        // vertical GIF background selector popup

    private static final int CARD_WIDTH_DP = 280;                    // card width, dp - matches TestModePopup so the two look related
    private static final int MAX_LIST_DP = 340;                      // cap on card height, dp; the list scrolls beyond this
    private static final int THUMB_DP = 56;                          // thumbnail edge length, dp
    private static final float DIM_AMOUNT = 0.45f;                   // dim applied to everything behind the card

    /**
     * Decoded first-frame thumbnails, keyed by document URI.
     *
     * Kept static so reopening the picker is instant: the folder rarely
     * changes, and a handful of small bitmaps is cheap to hold.
     */
    private static final LruCache<String, Bitmap> THUMBS = new LruCache<String, Bitmap>(64) { // shared thumbnail cache, 64 entries
        @Override protected int sizeOf(String key, Bitmap value) {     // reports each entry's "size" for the cache
            return 1;                                    // count entries, not bytes - all are THUMB_DP square
        }
    };

    private static final ExecutorService IO = Executors.newFixedThreadPool(2); // two workers: enough to decode off the UI thread without thrashing IO
    private static final Handler UI = new Handler(Looper.getMainLooper()); // posts decoded bitmaps back to their ImageView

    private final MainActivity ctx;                                   // host activity, needed for bgImageList and the apply path
    private PopupWindow popup;                                        // the currently shown popup instance, if any

    /**
     * Creates the popup helper bound to the host activity.
     *
     * @param ctx Host activity - needed for bgImageList and the apply path.
     */
    public BackgroundPopup(MainActivity ctx) {                        // stores the owning activity
        this.ctx = ctx;                                                // save context for later use in show()
    }

    /**
     * Builds and shows the GIF selector list popup.
     *
     * @param anchor      Any attached view; used only as the window token.
     * @param currentName File name of the active background, or null.
     * @returns void — displays the popup as a side effect.
     */
    public void show(View anchor, String currentName) {                // builds and displays the GIF selector popup
        // Guards against WindowManager.BadTokenException if the anchor's
        // activity finished (or the view detached) before this ran - see
        // ColorWheelPopup.show() for the full explanation.
        if (anchor.getWindowToken() == null) return;                   // anchor is detached, can't show safely
        if (ctx.isFinishing() || ctx.isDestroyed()) return;             // activity is going away, don't show

        final float dp   = ctx.getResources().getDisplayMetrics().density; // density for dp-to-px conversions
        // Two different accents on purpose: bandFill is the SOLID theme accent
        // for the header (tab_active_tint is a ~10% wash and renders nearly
        // invisible as a fill), rippleTint is that wash, correct for ripples.
        final int bandFill  = ThemeManager.getColor(ctx, R.color.skbar_settings_title); // solid accent for the header band
        final int accent    = ThemeManager.getColor(ctx, R.color.tab_active_tint); // wash accent, correct for ripple tint
        final int titleCol  = ThemeManager.getColor(ctx, R.color.skbar_settings_title); // title/selected row text color
        final int dimCol    = ThemeManager.getColor(ctx, R.color.skbar_section_text_color); // muted color for unselected labels
        final int cardBgCol = ThemeManager.getColor(ctx, R.color.skbar_whole_settings); // theme-resolved card background color
        final int rowFill   = _blend(cardBgCol, 0xFFFFFFFF, 0.07f);     // slightly lifted row surface

        LinearLayout card = new LinearLayout(ctx);                     // root vertical card container
        card.setOrientation(LinearLayout.VERTICAL);                    // stack header/bar/list/footer vertically

        // Header
        TextView header = new TextView(ctx);                           // "BACKGROUND" header text view
        header.setText("BACKGROUND");                                    // fixed header title
        header.setAllCaps(true);                                        // force uppercase display
        header.setLetterSpacing(0.14f);                                 // wide letter spacing for header style
        header.setTypeface(null, Typeface.BOLD);                        // bold header text
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);             // header text size, sp
        header.setTextColor(_idealInk(bandFill));          // reads on the solid band, any theme
        header.setGravity(Gravity.CENTER);                              // center header text
        header.setPadding(0, (int) (12 * dp), 0, (int) (12 * dp));      // vertical padding around header text
        GradientDrawable headerBg = new GradientDrawable();             // rounded-top header background
        headerBg.setColor(bandFill);                                     // fill header with solid accent
        float r = 16 * dp;                                              // corner radius in px
        headerBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});   // round only the top two corners
        header.setBackground(headerBg);                                 // apply header background
        card.addView(header);                                           // add header to card

        View bar = new View(ctx);                                      // thin divider bar under the header
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (2 * dp))); // full width, 2dp tall
        bar.setBackgroundColor(titleCol);                                // divider color matches title color
        card.addView(bar);                                              // add divider to card

        // Scrolling list
        LinearLayout list = new LinearLayout(ctx);                     // vertical container for GIF rows
        list.setOrientation(LinearLayout.VERTICAL);                    // stack rows vertically
        list.setPadding((int) (10 * dp), (int) (8 * dp), (int) (10 * dp), (int) (8 * dp)); // list inner padding

        List<DocumentFile> files = ctx.bgImageList;                    // read the current folder's GIF file list
        if (files == null || files.isEmpty()) {                        // no GIFs available to show
            TextView empty = new TextView(ctx);                        // empty-state message text view
            empty.setText("NO GIFS FOUND\nPick a folder below");        // empty-state message
            empty.setGravity(Gravity.CENTER);                           // center the message
            empty.setTextColor(dimCol);                                  // muted text color
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);          // empty-state text size, sp
            empty.setPadding(0, (int) (18 * dp), 0, (int) (18 * dp));   // vertical padding around message
            list.addView(empty);                                        // add empty-state message to list
        } else {                                                        // at least one GIF is available
            for (int i = 0; i < files.size(); i++) {                    // walk every GIF file
                final DocumentFile f = files.get(i);                    // this file's document handle
                final String name = (f.getName() == null) ? "?" : f.getName(); // resolve display name, fallback to "?"
                boolean active = name.equals(currentName);               // this is the currently applied background
                list.addView(_buildRow(f, name, active, dp, rowFill, titleCol, dimCol, accent)); // build and add this row
            }
        }

        ScrollView scroll = new ScrollView(ctx);                       // scroll wrapper for the GIF list
        scroll.setVerticalScrollBarEnabled(true);                       // show the scrollbar when scrolling
        scroll.addView(list);                                           // place the list inside the scroll view
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height initially
        scrollLp.weight = 1f;                                            // let the scroll area absorb extra vertical space
        scroll.setLayoutParams(scrollLp);                                // apply layout params
        card.addView(scroll);                                           // add scroll view to card

        // Folder picker, always reachable at the foot of the card
        card.addView(_buildDivider(dp));                                // divider above the footer action
        card.addView(_buildAction("CHOOSE FOLDER", dp, accent, titleCol, () -> {
            ctx._openBackgroundFolderPicker();                          // launch the SAF folder picker
            if (popup != null) popup.dismiss();                        // close this popup while picker opens
        }));

        GradientDrawable cardBg = new GradientDrawable();               // rounded card background
        cardBg.setColor(cardBgCol);                                     // fill with theme-resolved card color
        cardBg.setCornerRadius(16 * dp);                                 // uniform rounded corners
        cardBg.setStroke((int) (1 * dp), ThemeManager.getColor(ctx, R.color.stroke_line_color)); // thin themed border
        card.setBackground(cardBg);                                     // apply card background
        card.setClipToOutline(true);                                     // clip content to the rounded outline

        // Cap the card so a large folder scrolls instead of filling the screen.
        int maxH = (int) (MAX_LIST_DP * dp);                             // maximum list height in px
        scroll.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT; // start unconstrained, capped after layout
        scroll.setOnTouchListener((v, e) -> {                            // let the list intercept its own vertical scroll
            v.getParent().requestDisallowInterceptTouchEvent(true);      // stop the popup/parent from stealing the gesture
            return false;                                                // don't consume the event, let ScrollView handle it
        });

        popup = new PopupWindow(card, (int) (CARD_WIDTH_DP * dp),
                LinearLayout.LayoutParams.WRAP_CONTENT, true);          // build focusable popup around the card
        popup.setOutsideTouchable(true);                                  // tapping outside dismisses the popup
        popup.setFocusable(true);                                         // popup can receive focus/back-press
        popup.setBackgroundDrawable(new ColorDrawable(0));                // transparent popup background (card supplies its own)
        popup.setElevation(16 * dp);                                      // shadow elevation for the popup
        try {
            popup.showAtLocation(anchor, Gravity.CENTER, 0, 0);          // show dead-center over the anchor's window
        } catch (WindowManager.BadTokenException e) {
            return; // activity finished in the gap between the checks above and here
        }

        card.post(() -> {                                                // after layout, cap the scroll height if it overflowed
            if (scroll.getHeight() > maxH) {                             // list grew taller than the cap
                ViewGroup.LayoutParams lp = scroll.getLayoutParams();    // read current layout params
                lp.height = maxH;                                        // clamp height to the cap
                scroll.setLayoutParams(lp);                               // apply the clamped height
            }
        });

        _dimBehind(popup);                                                // dim the window behind the popup
        _animateIn(card);                                                 // play scale/fade entrance animation
    }

    /**
     * Builds one list row: GIF thumbnail, file name, and a tap that applies
     * it.
     *
     * @param f        Backing document.
     * @param name     File name shown next to the thumbnail.
     * @param active   True for the background currently applied.
     * @param dp       Display density.
     * @param rowFill  Row surface colour.
     * @param titleCol Accent/selected colour.
     * @param dimCol   Unselected label colour.
     * @param accent   Theme accent, used for the tap ripple.
     * @returns The built, clickable row view.
     */
    private View _buildRow(DocumentFile f, String name, boolean active, float dp,
                           int rowFill, int titleCol, int dimCol, int accent) { // builds one thumbnail/name list row
        LinearLayout row = new LinearLayout(ctx);                       // this row's horizontal container
        row.setOrientation(LinearLayout.HORIZONTAL);                    // lay thumbnail and label side by side
        row.setGravity(Gravity.CENTER_VERTICAL);                        // vertically center row content
        row.setPadding((int) (8 * dp), (int) (8 * dp), (int) (10 * dp), (int) (8 * dp)); // row inner padding

        GradientDrawable bg = new GradientDrawable();                    // row background drawable
        bg.setCornerRadius(10 * dp);                                     // rounded row corners
        bg.setColor(rowFill);                                            // lifted row surface fill
        bg.setStroke((int) ((active ? 2 : 1) * dp), active ? titleCol : _blend(rowFill, 0xFFFFFFFF, 0.10f)); // thicker/accented border if active
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(accent), bg, null)); // wrap in a tap ripple

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        rowLp.setMargins(0, (int) (3 * dp), 0, (int) (3 * dp));         // vertical spacing between rows
        row.setLayoutParams(rowLp);                                      // apply layout params

        FrameLayout frame = new FrameLayout(ctx);                       // thumbnail container (clips to rounded corners)
        int sz = (int) (THUMB_DP * dp);                                  // thumbnail edge length in px
        frame.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));   // fixed square size
        GradientDrawable thumbBg = new GradientDrawable();               // thumbnail placeholder background
        thumbBg.setCornerRadius(6 * dp);                                 // rounded thumbnail corners
        thumbBg.setColor(0xFF000000);                                    // black placeholder until decoded
        frame.setBackground(thumbBg);                                    // apply placeholder background
        frame.setClipToOutline(true);                                    // clip thumbnail image to rounded corners

        // A still first frame, not a GifDrawable. Decoding every GIF in the
        // folder in full - and then animating all of them at once - was what
        // made the picker slow to open; a picker only needs to show what each
        // file looks like.
        final android.widget.ImageView thumb = new android.widget.ImageView(ctx); // the thumbnail image view
        thumb.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP); // fill the frame, cropping as needed
        thumb.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)); // fill the thumbnail frame
        frame.addView(thumb);                                            // add image view to the thumbnail frame
        _loadThumb(thumb, f, sz);                                        // kick off cache-or-decode load for this thumbnail
        row.addView(frame);                                              // add thumbnail frame to the row

        TextView label = new TextView(ctx);                              // file name label
        label.setText(name);                                              // set the file's display name
        label.setMaxLines(2);                                             // allow wrapping to two lines
        label.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);   // truncate long names in the middle
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);              // label text size, sp
        label.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL); // bold if this is the active background
        label.setTextColor(active ? titleCol : dimCol);                  // accent color if active, muted otherwise
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);          // zero base width, fills remaining row space
        lLp.setMargins((int) (10 * dp), 0, 0, 0);                       // gap between thumbnail and label
        label.setLayoutParams(lLp);                                      // apply layout params
        row.addView(label);                                              // add label to the row

        row.setOnClickListener(v -> {                                    // tapping the row applies this background
            ctx._SetBackgroundImage(f);                                  // apply the tapped GIF as the background
            if (popup != null) popup.dismiss();                         // close the popup after applying
        });
        return row;                                                      // return the finished row view
    }

    /**
     * Fills one thumbnail, from cache if possible and off the UI thread if
     * not. The popup is shown before any decoding starts, so it opens
     * immediately and the images arrive as they are ready.
     *
     * @param view   Target image view.
     * @param f      Source document.
     * @param sizePx Target edge length in pixels.
     * @returns void — sets the view's bitmap as a side effect (may be async).
     */
    private void _loadThumb(final android.widget.ImageView view, final DocumentFile f, final int sizePx) { // loads thumbnail from cache or decodes async
        final String key = f.getUri().toString();                        // cache key: this document's URI

        Bitmap cached = THUMBS.get(key);                                 // check the shared cache first
        if (cached != null) {                                             // already decoded previously
            view.setImageBitmap(cached);                                  // apply immediately, no decode needed
            return;                                                       // done, nothing to schedule
        }

        IO.execute(() -> {                                                // decode off the UI thread
            final Bitmap bmp = _decodeThumb(f, sizePx);                   // decode this file's first frame
            if (bmp == null) return;                                     // decode failed, leave placeholder
            THUMBS.put(key, bmp);                                         // cache the decoded thumbnail
            UI.post(() -> {                                               // hop back to the UI thread to apply it
                // The card may already be gone by the time this lands.
                if (view.isAttachedToWindow()) view.setImageBitmap(bmp); // only apply if the view is still shown
            });
        });
    }

    /**
     * Decodes a GIF's first frame, downsampled to roughly the display size.
     * Two passes: bounds only, then a real decode with inSampleSize. That
     * keeps the decode cost proportional to the thumbnail rather than to
     * the source image, which for a full-screen background GIF is a large
     * difference.
     *
     * @param f      Source document.
     * @param sizePx Target edge length in pixels.
     * @returns Decoded bitmap, or null if the file could not be read.
     */
    private Bitmap _decodeThumb(DocumentFile f, int sizePx) {           // decodes a GIF's first frame, downsampled
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();  // options for the bounds-only pass
            bounds.inJustDecodeBounds = true;                            // only read dimensions, no pixel data
            try (InputStream in = ctx.getContentResolver().openInputStream(f.getUri())) { // open a stream to the file
                BitmapFactory.decodeStream(in, null, bounds);            // read bounds into `bounds`
            }

            int sample = 1;                                              // starting downsample factor
            int longest = Math.max(bounds.outWidth, bounds.outHeight);   // longest source dimension
            while (sizePx > 0 && (longest / sample) > sizePx * 2) sample <<= 1; // double sample until close to target size

            BitmapFactory.Options opts = new BitmapFactory.Options();    // options for the real decode pass
            opts.inSampleSize = sample;                                  // apply the computed downsample factor
            opts.inPreferredConfig = Bitmap.Config.RGB_565;   // no alpha needed behind an opaque frame
            try (InputStream in = ctx.getContentResolver().openInputStream(f.getUri())) { // reopen a fresh stream for the real decode
                return BitmapFactory.decodeStream(in, null, opts);       // decode and return the downsampled bitmap
            }
        } catch (Exception e) {                                          // any IO/decode failure
            android.util.Log.e("BG_POPUP", "Thumb decode failed: " + f.getName(), e); // log the failure with file name
            return null;                                                 // report failure to the caller
        }
    }

    /**
     * Builds the full-width outlined action row at the foot of the card.
     *
     * @param text     Row label.
     * @param dp       Display density.
     * @param accent   Ripple colour.
     * @param titleCol Text and outline colour.
     * @param onTap    Fired on tap.
     * @returns The built, clickable action row view.
     */
    private View _buildAction(String text, float dp, int accent, int titleCol, Runnable onTap) { // builds outlined footer action row
        TextView row = new TextView(ctx);                                // the action row text view
        row.setText(text);                                                // set the action label
        row.setAllCaps(true);                                             // force uppercase display
        row.setGravity(Gravity.CENTER);                                   // center action text
        row.setTypeface(null, Typeface.BOLD);                             // bold action label
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);                 // action text size, sp
        row.setTextColor(titleCol);                                       // theme-resolved action text color
        row.setPadding(0, (int) (12 * dp), 0, (int) (12 * dp));          // vertical padding around action text

        GradientDrawable bg = new GradientDrawable();                    // action row background drawable
        bg.setCornerRadius(10 * dp);                                     // rounded action row corners
        bg.setColor(0x00000000);                                         // transparent fill, outlined style
        bg.setStroke((int) (1 * dp), titleCol);                          // thin themed outline
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(accent), bg, null)); // wrap in a tap ripple

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT); // full width, wrap height
        lp.setMargins((int) (12 * dp), (int) (8 * dp), (int) (12 * dp), (int) (12 * dp)); // margins around the action row
        row.setLayoutParams(lp);                                          // apply layout params

        row.setOnClickListener(v -> onTap.run());                        // tapping the row fires the caller's action
        return row;                                                       // return the finished action row view
    }

    /**
     * Builds the hairline separator above the footer action.
     *
     * @param dp Display density.
     * @returns The divider view.
     */
    private View _buildDivider(float dp) {                              // builds a thin themed divider line
        View v = new View(ctx);                                          // the divider view
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (1 * dp)); // full width, 1dp tall
        lp.setMargins((int) (12 * dp), (int) (4 * dp), (int) (12 * dp), 0); // margins around the divider
        v.setLayoutParams(lp);                                            // apply layout params
        v.setBackgroundColor((ThemeManager.getColor(ctx, R.color.stroke_line_color) & 0x00FFFFFF) | 0x50000000); // theme-resolved color at fixed alpha
        return v;                                                         // return the finished divider view
    }

    /**
     * Picks black or white ink for a background, by perceived luminance -
     * keeps the header legible on any theme accent.
     *
     * @param bg Background ARGB (alpha ignored).
     * @returns 0xFF111111 on light backgrounds, 0xFFF3ECE2 on dark ones.
     */
    private int _idealInk(int bg) {                                     // picks legible ink color for a given background
        int r = (bg >> 16) & 0xFF, g = (bg >> 8) & 0xFF, b = bg & 0xFF;  // extract RGB components
        return ((r * 299 + g * 587 + b * 114) / 1000 > 128) ? 0xFF111111 : 0xFFF3ECE2; // perceived luminance decides ink color
    }

    /**
     * Mixes two ARGB colours (alpha channel fixed to opaque).
     *
     * @param a First colour.
     * @param b Second colour.
     * @param t Weight of b, 0..1.
     * @returns The blended, fully opaque ARGB color.
     */
    private int _blend(int a, int b, float t) {                         // linearly blends two colors, forcing full opacity
        int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;  // decompose color a's RGB channels
        int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;  // decompose color b's RGB channels
        return 0xFF000000                                                // fully opaque result
                | ((int) (ar + (br - ar) * t) << 16)                     // blended red channel
                | ((int) (ag + (bg - ag) * t) << 8)                      // blended green channel
                | ((int) (ab + (bb - ab) * t));                          // blended blue channel
    }

    /**
     * Dims the window behind the card, matching the other popups.
     *
     * @param p Popup whose host window should be dimmed.
     * @returns void — updates the popup's window layout params as a side effect.
     */
    private void _dimBehind(PopupWindow p) {                            // applies the FLAG_DIM_BEHIND window flag
        View container = p.getContentView().getRootView();               // popup's root view, holds the window layout params
        android.view.WindowManager wm =
                (android.view.WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE); // system window manager service
        android.view.WindowManager.LayoutParams lp =
                (android.view.WindowManager.LayoutParams) container.getLayoutParams(); // cast to window layout params
        lp.flags |= android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND; // enable dim-behind flag
        lp.dimAmount = DIM_AMOUNT;                                        // set dim strength
        wm.updateViewLayout(container, lp);                               // apply updated layout params
    }

    /**
     * Plays a short scale/fade entry so the card does not simply appear.
     *
     * @param card The card view to animate in.
     * @returns void — starts an animation as a side effect.
     */
    private void _animateIn(View card) {                                // scale+fade entrance animation
        card.setAlpha(0f);                                                // start fully transparent
        card.setScaleX(0.92f);                                            // start slightly shrunk horizontally
        card.setScaleY(0.92f);                                            // start slightly shrunk vertically
        card.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)                         // animate to full size/opacity
                .setDuration(160)                                         // over 160ms
                .setInterpolator(new DecelerateInterpolator())           // decelerating easing
                .start();                                                  // begin the animation
    }
}

package com.fuzz.colors;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================
 *  StartupIssuesPopup.java
 * ============================================================
 *  Paged "one issue at a time" card shown on app open whenever the
 *  SmartTV/diffuser is reporting a refill need or an active fault -
 *  never on a clean/nominal state. Unlike DiffuserUsagePopup (on-demand,
 *  dismiss-anywhere), this is re-shown on every single app open while
 *  the underlying condition persists, so it deliberately does NOT block
 *  outside-tap the way DiffuserUsagePopup does: the whole point is the
 *  user can't miss it, so it can only be closed via CLOSE or by paging
 *  through every issue (see _show() for the outside-touch lockout,
 *  mirroring UpdatePopup._show()'s belt-and-suspenders approach).
 *
 *  Card layout, one issue in view at a time:
 *      ( colored circle )
 *        Issue title
 *        Issue subtitle
 *         • • •            <- page dots, current issue highlighted
 *      [ BACK ]  [ NEXT ]  <- NEXT becomes CLOSE on the last issue
 *
 *  Usage (see MainActivity._checkStartupIssues()):
 *      List<Issue> issues = ...;
 *      if (!issues.isEmpty()) new StartupIssuesPopup(Main).show(anchor, issues);
 * ============================================================
 */
public class StartupIssuesPopup {

    private static final int CARD_WIDTH_DP = 250;
    private static final float DIM_AMOUNT = 0.45f;

    /** One issue: what to show, and the accent colour (severity) to tint it with. */
    public static class Issue {
        public final String title;
        public final String subtitle;
        public final int accentColorRes;

        public Issue(String title, String subtitle, int accentColorRes) {
            this.title = title;
            this.subtitle = subtitle;
            this.accentColorRes = accentColorRes;
        }
    }

    private final Context ctx;
    private PopupWindow popup;

    public StartupIssuesPopup(Context ctx) {
        this.ctx = ctx;
    }

    public void show(View anchor, List<Issue> issues) {
        if (issues == null || issues.isEmpty()) return;
        if (anchor.getWindowToken() == null) return;
        if (ctx instanceof Activity) {
            Activity act = (Activity) ctx;
            if (act.isFinishing() || act.isDestroyed()) return;
        }

        float dp = ctx.getResources().getDisplayMetrics().density;
        int titleCol  = ThemeManager.getColor(ctx, R.color.skbar_settings_title);
        int cardBgCol = ThemeManager.getColor(ctx, R.color.skbar_whole_settings);
        int strokeCol = ThemeManager.getColor(ctx, R.color.stroke_line_color);
        int rowFill   = _blend(cardBgCol, 0xFFFFFFFF, 0.07f);

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding((int) (20 * dp), (int) (22 * dp), (int) (20 * dp), (int) (18 * dp));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(cardBgCol);
        cardBg.setCornerRadius(16 * dp);
        cardBg.setStroke((int) dp, strokeCol);
        card.setBackground(cardBg);
        card.setClipToOutline(true);

        View badge = new View(ctx);
        int badgeSize = (int) (48 * dp);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(badgeSize, badgeSize);
        badgeLp.gravity = Gravity.CENTER_HORIZONTAL;
        badge.setLayoutParams(badgeLp);
        card.addView(badge);

        TextView titleTv = new TextView(ctx);
        titleTv.setTypeface(null, Typeface.BOLD);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setPadding(0, (int) (12 * dp), 0, (int) (4 * dp));
        card.addView(titleTv);

        TextView subTv = new TextView(ctx);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subTv.setTextColor(titleCol);
        subTv.setAlpha(0.75f);
        subTv.setGravity(Gravity.CENTER);
        card.addView(subTv);

        LinearLayout dotsRow = new LinearLayout(ctx);
        dotsRow.setOrientation(LinearLayout.HORIZONTAL);
        dotsRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dotsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dotsLp.gravity = Gravity.CENTER_HORIZONTAL;
        dotsLp.setMargins(0, (int) (14 * dp), 0, (int) (14 * dp));
        dotsRow.setLayoutParams(dotsLp);
        View[] dots = new View[issues.size()];
        for (int i = 0; i < issues.size(); i++) {
            View dot = new View(ctx);
            int dotSize = (int) (6 * dp);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dotSize, dotSize);
            if (i > 0) dLp.setMargins((int) (4 * dp), 0, 0, 0);
            dot.setLayoutParams(dLp);
            GradientDrawable dBg = new GradientDrawable();
            dBg.setShape(GradientDrawable.OVAL);
            dot.setBackground(dBg);
            dots[i] = dot;
            dotsRow.addView(dot);
        }
        // Only show the dots row when there's more than one issue to page through.
        dotsRow.setVisibility(issues.size() > 1 ? View.VISIBLE : View.GONE);
        card.addView(dotsRow);

        LinearLayout navRow = new LinearLayout(ctx);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        navRow.setLayoutParams(navLp);

        TextView backBtn = _navButton(dp, "BACK", rowFill, strokeCol, titleCol, false);
        TextView nextBtn = _navButton(dp, issues.size() > 1 ? "NEXT" : "CLOSE", 0, 0, 0, true);
        _tintPrimaryButton(nextBtn, dp);

        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams nextLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        nextLp.setMargins((int) (8 * dp), 0, 0, 0);
        backBtn.setLayoutParams(backLp);
        nextBtn.setLayoutParams(nextLp);
        backBtn.setVisibility(issues.size() > 1 ? View.VISIBLE : View.GONE);

        navRow.addView(backBtn);
        navRow.addView(nextBtn);
        card.addView(navRow);

        final int[] indexHolder = {0};
        Runnable render = () -> {
            Issue issue = issues.get(indexHolder[0]);
            int accent = ContextCompat_getColor(issue.accentColorRes);
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setShape(GradientDrawable.OVAL);
            badgeBg.setColor(accent);
            badge.setBackground(badgeBg);
            titleTv.setText(issue.title);
            titleTv.setTextColor(accent);
            subTv.setText(issue.subtitle);
            for (int i = 0; i < dots.length; i++) {
                GradientDrawable dBg = (GradientDrawable) dots[i].getBackground();
                dBg.setColor(i == indexHolder[0] ? accent : rowFill);
            }
            nextBtn.setText(indexHolder[0] == issues.size() - 1 ? "CLOSE" : "NEXT");
        };
        render.run();

        backBtn.setOnClickListener(v -> {
            indexHolder[0] = (indexHolder[0] - 1 + issues.size()) % issues.size();
            render.run();
        });
        nextBtn.setOnClickListener(v -> {
            if (indexHolder[0] == issues.size() - 1) {
                if (popup != null) popup.dismiss();
            } else {
                indexHolder[0] = (indexHolder[0] + 1) % issues.size();
                render.run();
            }
        });

        int widthPx = (int) (CARD_WIDTH_DP * dp);
        popup = new PopupWindow(card, widthPx, LinearLayout.LayoutParams.WRAP_CONTENT, true);
        // Deliberately NOT dismissible by tapping outside - see class doc.
        // Mirrors UpdatePopup._show()'s belt-and-suspenders lockout: an
        // outside-tap swallow via setTouchInterceptor() on top of
        // setOutsideTouchable(false)/_blockOutsideTouches(), since the
        // latter two alone weren't reliably enough to stop an outside tap
        // from dismissing UpdatePopup on-device.
        popup.setOutsideTouchable(false);
        popup.setTouchInterceptor((v, event) -> event.getActionMasked() == MotionEvent.ACTION_OUTSIDE);
        popup.setFocusable(true);
        popup.setBackgroundDrawable(new ColorDrawable(0));
        popup.setElevation(16 * dp);
        try {
            popup.showAtLocation(anchor, Gravity.CENTER, 0, 0);
        } catch (WindowManager.BadTokenException e) {
            return;
        }

        _dimBehind(popup);
        _blockOutsideTouches(popup);
        _animateIn(card);
    }

    private int ContextCompat_getColor(int colorRes) {
        return androidx.core.content.ContextCompat.getColor(ctx, colorRes);
    }

    private TextView _navButton(float dp, String text, int fill, int strokeCol, int textCol, boolean primary) {
        TextView btn = new TextView(ctx);
        btn.setText(text);
        btn.setAllCaps(true);
        btn.setLetterSpacing(0.06f);
        btn.setTypeface(null, Typeface.BOLD);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(0, (int) (10 * dp), 0, (int) (10 * dp));
        btn.setClickable(true);
        btn.setFocusable(true);
        if (!primary) {
            btn.setTextColor(textCol);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(fill);
            bg.setCornerRadius(10 * dp);
            bg.setStroke((int) dp, strokeCol);
            btn.setBackground(bg);
        }
        return btn;
    }

    /** Fills the primary (NEXT/CLOSE) button once render() knows the current issue's accent colour. */
    private void _tintPrimaryButton(TextView btn, float dp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ThemeManager.getColor(ctx, R.color.tab_active_tint));
        bg.setCornerRadius(10 * dp);
        btn.setBackground(bg);
        btn.setTextColor(ThemeManager.getColor(ctx, R.color.skbar_settings_title));
    }

    private void _dimBehind(PopupWindow p) {
        View root = p.getContentView().getRootView();
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null || !(root.getLayoutParams() instanceof WindowManager.LayoutParams)) return;
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) root.getLayoutParams();
        lp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;
        lp.dimAmount = DIM_AMOUNT;
        wm.updateViewLayout(root, lp);
    }

    /** See UpdatePopup._blockOutsideTouches() for why this is needed alongside setOutsideTouchable(false). */
    private void _blockOutsideTouches(PopupWindow p) {
        View root = p.getContentView().getRootView();
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null || !(root.getLayoutParams() instanceof WindowManager.LayoutParams)) return;
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) root.getLayoutParams();
        lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        wm.updateViewLayout(root, lp);
    }

    private void _animateIn(View card) {
        card.setScaleX(0.88f);
        card.setScaleY(0.88f);
        card.setAlpha(0f);
        card.animate().scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(160).setInterpolator(new DecelerateInterpolator()).start();
    }

    private int _blend(int a, int b, float t) {
        int aA = (a >> 24) & 0xFF, aR = (a >> 16) & 0xFF, aG = (a >> 8) & 0xFF, aB = a & 0xFF;
        int bA = (b >> 24) & 0xFF, bR = (b >> 16) & 0xFF, bG = (b >> 8) & 0xFF, bB = b & 0xFF;
        return ((int) (aA + (bA - aA) * t) << 24)
             | ((int) (aR + (bR - aR) * t) << 16)
             | ((int) (aG + (bG - aG) * t) << 8)
             |  (int) (aB + (bB - aB) * t);
    }
}

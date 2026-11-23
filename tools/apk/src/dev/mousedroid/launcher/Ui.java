package dev.mousedroid.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Small helpers for the launcher's code-built screens (the APK has no layout resources). */
final class Ui
{
    static final int BG = 0xFF121212, CARD = 0xFF1E1E1E, TEXT = 0xFFEDE6D6, DIM = 0xFF9A9384,
        ACCENT = 0xFFE8C46A, ACCENT_TEXT = 0xFF1A1A1A, DANGER = 0xFFE07A6A;

    private Ui() {}

    static int dp(Context c, float v)
    {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics());
    }

    static TextView text(Context c, String s, float sp, int color, boolean bold)
    {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return t;
    }

    static Button button(Context c, String s, boolean primary)
    {
        Button b = new Button(c);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, primary ? 20 : 15);
        b.setTextColor(primary ? ACCENT_TEXT : TEXT);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(c, 10));
        bg.setColor(primary ? ACCENT : 0xFF2C2C2C);
        b.setBackground(bg);
        b.setBackgroundTintList((ColorStateList) null);
        int h = dp(c, primary ? 14 : 10), w = dp(c, 16);
        b.setPadding(w, h, w, h);
        b.setStateListAnimator(null);
        return b;
    }

    static LinearLayout card(Context c)
    {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(c, 12));
        bg.setColor(CARD);
        l.setBackground(bg);
        int p = dp(c, 16);
        l.setPadding(p, p, p, p);
        return l;
    }

    static LinearLayout.LayoutParams matchWrap(Context c, int topMarginDp)
    {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, topMarginDp);
        return lp;
    }

    static LinearLayout row(Context c)
    {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams weight(Context c, int leftMarginDp)
    {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(c, leftMarginDp);
        return lp;
    }

    /**
     * A card that shows only its title and a one-line summary until tapped, then its body.
     * Whether it is open is remembered (launcher prefs, "open_" + key).
     */
    static final class Section
    {
        final LinearLayout root, body;
        /** The line under the title; the cards write their state here so it shows while closed. */
        final TextView summary;
        private final TextView chevron;
        private final LinearLayout header;
        private final SharedPreferences prefs;
        private final String key;

        Section(Context c, String title, String key)
        {
            this.key = key;
            prefs = c.getSharedPreferences("launcher", Context.MODE_PRIVATE);
            root = card(c);
            root.setPadding(0, 0, 0, 0);
            root.setClipToOutline(true);   // the header's ripple keeps to the rounded corners

            header = row(c);
            int p = dp(c, 16);
            header.setPadding(p, dp(c, 14), dp(c, 12), dp(c, 14));
            TypedValue tv = new TypedValue();
            c.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
            header.setBackgroundResource(tv.resourceId);
            LinearLayout texts = new LinearLayout(c);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(text(c, title, 16, TEXT, true));
            summary = text(c, "", 13, DIM, false);
            summary.setMaxLines(2);
            summary.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(summary);
            header.addView(texts, weight(c, 0));
            chevron = text(c, "›", 24, DIM, false);
            chevron.setGravity(Gravity.CENTER);
            header.addView(chevron, new LinearLayout.LayoutParams(dp(c, 28), dp(c, 28)));
            root.addView(header, matchWrap(c, 0));

            body = new LinearLayout(c);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setPadding(p, 0, p, p);
            root.addView(body, matchWrap(c, 0));

            header.setOnClickListener(v -> setExpanded(!expanded(), true));
            setExpanded(key != null && prefs.getBoolean("open_" + key, false), false);
        }

        /** A row that opens something else instead of a body. */
        Section link(Runnable onTap)
        {
            body.setVisibility(View.GONE);
            header.setOnClickListener(v -> onTap.run());
            return this;
        }

        boolean expanded() { return body.getVisibility() == View.VISIBLE; }

        void setExpanded(boolean open, boolean remember)
        {
            body.setVisibility(open ? View.VISIBLE : View.GONE);
            chevron.animate().rotation(open ? 90 : 0).setDuration(remember ? 150 : 0).start();
            if (remember && key != null) prefs.edit().putBoolean("open_" + key, open).apply();
        }
    }

    static void enable(View v, boolean on)
    {
        v.setEnabled(on);
        v.setAlpha(on ? 1f : 0.45f);
    }

    static int transparent() { return Color.TRANSPARENT; }
}

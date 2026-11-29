package com.r1.app;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 纯代码构建 UI 的辅助方法，避免大量 XML 与 findViewByld 噪音 */
public final class Ui {

    public static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    public static int color(Context c, int res) {
        return c.getResources().getColor(res);
    }

    /** 圆角背景 */
    public static GradientDrawable round(Context c, int fill, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    /** 带描边的圆角背景 */
    public static GradientDrawable roundStroke(Context c, int fill, int stroke, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(c, radiusDp));
        g.setStroke(dp(c, 1), stroke);
        return g;
    }

    public static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    public static TextView text(Context c, String s, float sizeSp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        return t;
    }

    public static TextView title(Context c, String s) {
        TextView t = text(c, s, 15f, color(c, R.color.tx));
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    public static TextView sub(Context c, String s) {
        return text(c, s, 12f, color(c, R.color.tx2));
    }

    /** 卡片容器：白底圆角 + 内边距 */
    public static LinearLayout card(Context c) {
        LinearLayout l = column(c);
        l.setBackground(roundStroke(c, color(c, R.color.card), color(c, R.color.line), 14f));
        int p = dp(c, 14);
        l.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 12);
        l.setLayoutParams(lp);
        return l;
    }

    /** 卡片标题行 */
    public static LinearLayout cardHeader(Context c, String title, String right) {
        LinearLayout r = row(c);
        TextView t = title(c, title);
        r.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (right != null) {
            TextView v = sub(c, right);
            r.addView(v);
        }
        return r;
    }

    public static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    public static LinearLayout.LayoutParams wrapWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /** 小按钮 */
    public static Button button(Context c, String label, boolean primary) {
        Button b = new Button(c);
        b.setText(label);
        b.setTextSize(13f);
        b.setAllCaps(false);
        b.setTextColor(primary ? Color.WHITE : color(c, R.color.tx));
        b.setBackground(round(c, primary ? color(c, R.color.pri) : color(c, R.color.card2), 10f));
        b.setPadding(dp(c, 14), dp(c, 0), dp(c, 14), 0);
        b.setMinHeight(dp(c, 40));
        b.setMinWidth(0);
        b.setStateListAnimator(null);
        return b;
    }

    /** 分隔线 */
    public static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(color(c, R.color.line));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 1));
        lp.topMargin = dp(c, 10);
        lp.bottomMargin = dp(c, 10);
        v.setLayoutParams(lp);
        return v;
    }

    /** 一行「标签 —— 值」 */
    public static LinearLayout infoRow(Context c, String label, String value) {
        LinearLayout r = row(c);
        r.setPadding(0, dp(c, 5), 0, dp(c, 5));
        TextView l = text(c, label, 13f, color(c, R.color.tx2));
        TextView v = text(c, value, 13f, color(c, R.color.tx));
        r.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        r.addView(v);
        return r;
    }
}

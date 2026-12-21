package com.lead.amoo;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.CompoundButton;
import android.widget.Switch;
import android.widget.TextView;

/**
 * Amoo Obsidian Glass design system tokens & reusable native drawables.
 * Pure Android framework (API 30+), zero external dependencies.
 */
final class UiStyle {

    // ---- Surface & Canvas (Aligned 1:1 with Amoo native dark obsidian glass) ----
    static final int BG_CANVAS      = 0xFF0E0E10;
    static final int BG_CARD        = 0xFF1A1A1C;
    static final int BG_CARD_ALT    = 0x14FFFFFF; // amoo_content_card_bg (#14ffffff)
    static final int BG_GLASS_ACTIVE = 0x26FFFFFF; // active translucent glass pill
    static final int BG_INPUT       = 0x12FFFFFF;
    static final int BG_INPUT_FOCUS = 0x1DFFFFFF;
    static final int BG_SHEET       = 0xFF141416; // solid obsidian matte (zero background text bleed-through)
    static final int BG_SCRIM       = 0x80000000;
    static final int BG_PILL        = 0xCC1E1E20; // matches native bottom input pill
    static final int BG_FLOAT       = 0xF2151517;
    static final int BG_SCRIM_TOP   = 0xEE0E0E10;

    // ---- Borders & Dividers ----
    static final int STROKE_CARD    = 0x14FFFFFF;
    static final int STROKE_CONTROL = 0x22FFFFFF;
    static final int STROKE_SHEET   = 0x1FFFFFFF;
    static final int STROKE_FOCUS   = 0x99FFFFFF;
    static final int DIVIDER        = 0x12FFFFFF;

    // ---- Typography ----
    static final int TEXT_PRIMARY   = 0xF2FFFFFF;
    static final int TEXT_SECONDARY = 0x99FFFFFF;
    static final int TEXT_MUTED     = 0x66FFFFFF;
    static final int TEXT_HINT      = 0x59FFFFFF;

    // ---- Refined Amoo Warm Coral Accent (used sparingly for dots/CTAs, never loud outlines) ----
    static final int ACCENT         = 0xFFF3A382;
    static final int ACCENT_TEXT    = 0xFFF6BEA6;
    static final int ACCENT_SOFT    = 0x1CF3A382;
    static final int ACCENT_STROKE  = 0x3DF3A382;
    static final int ACCENT_DARK    = 0xFF141416;

    static final int SUCCESS        = 0xFF56D69B;
    static final int SUCCESS_SOFT   = 0x2256D69B;
    static final int SUCCESS_STROKE = 0x4456D69B;

    static final int DANGER         = 0xFFFF8686;
    static final int DANGER_SOFT    = 0x26FF5C5C;
    static final int DANGER_STROKE  = 0x48FF7878;

    static final int RIPPLE_LIGHT   = 0x22FFFFFF;
    static final int RIPPLE_ACCENT  = 0x33F3A382;

    private static Typeface sMedium;

    private UiStyle() { }

    static int dp(Context c, float v) {
        float d = c != null ? c.getResources().getDisplayMetrics().density : 2.5f;
        return Math.round(v * d);
    }

    static float dpf(Context c, float v) {
        float d = c != null ? c.getResources().getDisplayMetrics().density : 2.5f;
        return v * d;
    }

    static Typeface medium() {
        if (sMedium == null) {
            try { sMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL); }
            catch (Throwable ignore) { sMedium = Typeface.DEFAULT_BOLD; }
        }
        return sMedium;
    }

    static GradientDrawable rounded(int fill, float radiusPx, int strokeColor, int strokePx) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(radiusPx);
        if (strokePx > 0 && strokeColor != 0) g.setStroke(strokePx, strokeColor);
        return g;
    }

    static GradientDrawable rounded(Context c, int fill, float radiusDp, int strokeColor, float strokeDp) {
        return rounded(fill, dpf(c, radiusDp), strokeColor, strokeDp > 0 ? Math.max(1, dp(c, strokeDp)) : 0);
    }

    /** Amoo native full-width bottom sheet background: rounded top corners only, flush bottom. */
    static GradientDrawable roundedTop(Context c, int fill, float topRadiusDp, int strokeColor, float strokeDp) {
        float r = dpf(c, topRadiusDp);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        if (strokeDp > 0 && strokeColor != 0) g.setStroke(Math.max(1, dp(c, strokeDp)), strokeColor);
        return g;
    }

    static Drawable rippleRounded(Context c, int fill, float radiusDp, int strokeColor, float strokeDp, int rippleColor) {
        GradientDrawable content = rounded(c, fill, radiusDp, strokeColor, strokeDp);
        GradientDrawable mask = rounded(c, 0xFFFFFFFF, radiusDp, 0, 0);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    static Drawable rippleRounded(Context c, int fill, float radiusDp, int strokeColor, float strokeDp) {
        return rippleRounded(c, fill, radiusDp, strokeColor, strokeDp, RIPPLE_LIGHT);
    }

    static void styleCursor(Context c, android.widget.EditText et) {
        if (et == null) return;
        try {
            et.setHighlightColor(ACCENT_SOFT);
            GradientDrawable cur = new GradientDrawable();
            cur.setShape(GradientDrawable.RECTANGLE);
            cur.setColor(ACCENT);
            cur.setCornerRadius(dpf(c, 1));
            cur.setSize(Math.max(2, dp(c, 2)), dp(c, 20));
            et.setTextCursorDrawable(cur);
        } catch (Throwable ignore) { }
    }

    static StateListDrawable inputBg(Context c, float radiusDp) {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_focused},
                rounded(c, BG_INPUT_FOCUS, radiusDp, STROKE_FOCUS, 1.2f));
        sld.addState(new int[]{},
                rounded(c, BG_INPUT, radiusDp, STROKE_CARD, 1f));
        return sld;
    }

    static void clipRounded(View v, final float radiusPx) {
        if (v == null) return;
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        v.setClipToOutline(true);
    }

    static void applyPressScale(final View v) {
        if (v == null) return;
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    view.animate().scaleX(0.97f).scaleY(0.97f).setDuration(85).start();
                } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                }
                return false;
            }
        });
    }

    static TextView pillBadge(Context c, String text, int textColor, int bgColor, int strokeColor) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTypeface(medium());
        tv.setIncludeFontPadding(false);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(c, 8), dp(c, 3.5f), dp(c, 8), dp(c, 3.5f));
        tv.setBackground(rounded(c, bgColor, 99, strokeColor, strokeColor != 0 ? 0.8f : 0));
        return tv;
    }

    /** Crisp custom-styled native Switch with unambiguous ON (coral-peach) vs OFF (obsidian slate) track & white thumb. */
    static Switch styledSwitch(Context c, boolean checked, CompoundButton.OnCheckedChangeListener listener) {
        Switch sw = new Switch(c);
        sw.setShowText(false);
        sw.setThumbDrawable(makeThumb(c));
        sw.setTrackDrawable(makeTrack(c));
        sw.setSwitchMinWidth(dp(c, 48));
        sw.setChecked(checked);
        if (listener != null) sw.setOnCheckedChangeListener(listener);
        return sw;
    }

    private static Drawable makeThumb(Context c) {
        int size = dp(c, 22);
        int inset = dp(c, 3);
        GradientDrawable on = new GradientDrawable();
        on.setShape(GradientDrawable.OVAL);
        on.setColor(0xFFFFFFFF);
        on.setSize(size, size);

        GradientDrawable off = new GradientDrawable();
        off.setShape(GradientDrawable.OVAL);
        off.setColor(0xFFB4BAC8);
        off.setSize(size, size);

        LayerDrawable onWrap = new LayerDrawable(new Drawable[]{on});
        onWrap.setLayerInset(0, inset, inset, inset, inset);
        LayerDrawable offWrap = new LayerDrawable(new Drawable[]{off});
        offWrap.setLayerInset(0, inset, inset, inset, inset);

        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_checked}, onWrap);
        sld.addState(new int[]{}, offWrap);
        return sld;
    }

    private static Drawable makeTrack(Context c) {
        int w = dp(c, 48);
        int h = dp(c, 28);
        float r = h / 2f;

        GradientDrawable on = new GradientDrawable();
        on.setShape(GradientDrawable.RECTANGLE);
        on.setColor(0xFFE89674);
        on.setCornerRadius(r);
        on.setSize(w, h);

        GradientDrawable off = new GradientDrawable();
        off.setShape(GradientDrawable.RECTANGLE);
        off.setColor(0xFF2C2C2E);
        off.setStroke(Math.max(1, dp(c, 1)), 0x1AFFFFFF);
        off.setCornerRadius(r);
        off.setSize(w, h);

        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_checked}, on);
        sld.addState(new int[]{}, off);
        return sld;
    }

    // ---- Crisp Vector-Drawn Icon Drawables ----

    static final int ICON_CHEVRON_RIGHT = 1;
    static final int ICON_CHEVRON_LEFT  = 2;
    static final int ICON_CHEVRON_DOWN  = 3;
    static final int ICON_CHEVRON_UP    = 4;
    static final int ICON_CHECK         = 5;
    static final int ICON_CLOSE         = 6;
    static final int ICON_EYE_OPEN      = 7;
    static final int ICON_EYE_OFF       = 8;
    static final int ICON_REFRESH       = 9;

    static Drawable icon(Context c, int kind, int color, float sizeDp) {
        return new VectorIcon(c, kind, color, dp(c, sizeDp));
    }

    private static final class VectorIcon extends Drawable {
        final int kind;
        final int sizePx;
        final Paint paint;
        final float strokePx;

        VectorIcon(Context c, int kind, int color, int sizePx) {
            this.kind = kind;
            this.sizePx = sizePx;
            this.strokePx = Math.max(2f, dpf(c, 1.75f));
            this.paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            this.paint.setColor(color);
            this.paint.setStyle(Paint.Style.STROKE);
            this.paint.setStrokeWidth(strokePx);
            this.paint.setStrokeCap(Paint.Cap.ROUND);
            this.paint.setStrokeJoin(Paint.Join.ROUND);
            setBounds(0, 0, sizePx, sizePx);
        }

        @Override public int getIntrinsicWidth() { return sizePx; }
        @Override public int getIntrinsicHeight() { return sizePx; }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            float l = b.left;
            float t = b.top;
            Path p = new Path();
            switch (kind) {
                case ICON_CHEVRON_RIGHT:
                    p.moveTo(l + w * 0.36f, t + h * 0.22f);
                    p.lineTo(l + w * 0.66f, t + h * 0.50f);
                    p.lineTo(l + w * 0.36f, t + h * 0.78f);
                    canvas.drawPath(p, paint);
                    break;
                case ICON_CHEVRON_LEFT:
                    p.moveTo(l + w * 0.64f, t + h * 0.22f);
                    p.lineTo(l + w * 0.34f, t + h * 0.50f);
                    p.lineTo(l + w * 0.64f, t + h * 0.78f);
                    canvas.drawPath(p, paint);
                    break;
                case ICON_CHEVRON_DOWN:
                    p.moveTo(l + w * 0.22f, t + h * 0.38f);
                    p.lineTo(l + w * 0.50f, t + h * 0.66f);
                    p.lineTo(l + w * 0.78f, t + h * 0.38f);
                    canvas.drawPath(p, paint);
                    break;
                case ICON_CHEVRON_UP:
                    p.moveTo(l + w * 0.22f, t + h * 0.64f);
                    p.lineTo(l + w * 0.50f, t + h * 0.36f);
                    p.lineTo(l + w * 0.78f, t + h * 0.64f);
                    canvas.drawPath(p, paint);
                    break;
                case ICON_CHECK:
                    p.moveTo(l + w * 0.20f, t + h * 0.52f);
                    p.lineTo(l + w * 0.42f, t + h * 0.74f);
                    p.lineTo(l + w * 0.82f, t + h * 0.28f);
                    canvas.drawPath(p, paint);
                    break;
                case ICON_CLOSE:
                    canvas.drawLine(l + w * 0.26f, t + h * 0.26f, l + w * 0.74f, t + h * 0.74f, paint);
                    canvas.drawLine(l + w * 0.74f, t + h * 0.26f, l + w * 0.26f, t + h * 0.74f, paint);
                    break;
                case ICON_EYE_OPEN:
                    p.moveTo(l + w * 0.10f, t + h * 0.50f);
                    p.quadTo(l + w * 0.50f, t + h * 0.14f, l + w * 0.90f, t + h * 0.50f);
                    p.quadTo(l + w * 0.50f, t + h * 0.86f, l + w * 0.10f, t + h * 0.50f);
                    canvas.drawPath(p, paint);
                    canvas.drawCircle(l + w * 0.50f, t + h * 0.50f, w * 0.13f, paint);
                    break;
                case ICON_EYE_OFF:
                    p.moveTo(l + w * 0.10f, t + h * 0.50f);
                    p.quadTo(l + w * 0.50f, t + h * 0.16f, l + w * 0.90f, t + h * 0.50f);
                    p.quadTo(l + w * 0.50f, t + h * 0.84f, l + w * 0.10f, t + h * 0.50f);
                    canvas.drawPath(p, paint);
                    canvas.drawLine(l + w * 0.20f, t + h * 0.82f, l + w * 0.80f, t + h * 0.18f, paint);
                    break;
                case ICON_REFRESH:
                    RectF rf = new RectF(l + w * 0.20f, t + h * 0.20f, l + w * 0.80f, t + h * 0.80f);
                    canvas.drawArc(rf, -45f, 285f, false, paint);
                    p.moveTo(l + w * 0.64f, t + h * 0.16f);
                    p.lineTo(l + w * 0.82f, t + h * 0.24f);
                    p.lineTo(l + w * 0.70f, t + h * 0.40f);
                    canvas.drawPath(p, paint);
                    break;
            }
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}

package com.lead.amoo;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * 虚拟屏悬浮控件（无黑边纯图标浮球 + 多虚屏零黑闪原位切换 PiP）：
 *  - 最小形态：直接展示干净无黑边的应用图标（无暗色厚底框）+ 轻白描边在线绿点（多屏时显示数量徽章）；
 *  - 展开形态：首帧同步预填缓存画面消除灰黑占位闪；支持顶部多虚屏标签条（屏1/屏2/…）零闪烁原位切换；
 *  - 任务列表：圆角玻璃卡片，按全部虚拟屏列出任务并支持拉真屏或切屏。
 */
final class FloatWin {
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP  = ViewGroup.LayoutParams.WRAP_CONTENT;

    private static Context appCtx;
    private static WindowManager wm;
    private static View miniView;
    private static TextView miniBadge;
    private static View winRoot;
    private static ImageView preview;
    private static TextView previewPlaceholder;
    private static TextView bReal;
    private static LinearLayout slotBar;
    private static View listView;
    private static WindowManager.LayoutParams lp;
    private static volatile boolean shown = false;
    private static volatile boolean expanded = false;
    private static int pvW = 500, pvH = 1080;
    private static int savedMiniX = -1, savedMiniY = -1;
    private static int savedWinX = -1, savedWinY = -1;
    private static float downX = 0, downY = 0;
    private static long lastRenderedAt = -1L;
    private static int lastRenderedSlot = -1;
    private static Handler h;
    private static Runnable tick;

    private FloatWin() { }

    static boolean isShown() { return shown; }
    private static volatile boolean forced = false;
    static boolean isForced() { return forced; }
    static void force(boolean f) { forced = f; if (!f) hide(); }

    static void show(final Context c) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            new Handler(Looper.getMainLooper()).post(new Runnable() { public void run() { show(c); } });
            return;
        }
        showOnMain(c);
    }

    /** 槽位增删或切换时原位刷新浮球徽章 / 多虚屏标签 / 实时画面（绝不重建窗口，零黑闪）。 */
    static void notifySlotChanged() {
        if (!shown) return;
        Runnable r = new Runnable() {
            @Override public void run() {
                if (!shown) return;
                updateMiniBadge();
                if (expanded) {
                    rebuildSlotBar();
                    lastRenderedSlot = -1;
                    lastRenderedAt = -1L;
                    refreshPreviewNow();
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else new Handler(Looper.getMainLooper()).post(r);
    }

    private static synchronized void showOnMain(Context c) {
        if (shown) {
            updateMiniBadge();
            return;
        }
        try {
            appCtx = c.getApplicationContext();
            wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
            addMini();
            shown = true;
            h = new Handler(Looper.getMainLooper());
            tick = new Runnable() { @Override public void run() {
                if (!shown) return;
                try {
                    updateMiniBadge();
                    if (expanded && preview != null && !VsScreen.pulled) {
                        refreshPreviewIfDirty();
                    }
                    if (expanded && bReal != null) {
                        updateRealBtn(VsScreen.pulled);
                    }
                } catch (Throwable ignore) { }
                h.postDelayed(this, expanded ? 350 : 900);
            }};
            h.post(tick);
        } catch (Throwable t) {
            shown = false;
            Log.w("AmooLsp", "FloatWin.show: " + t);
        }
    }

    private static void refreshPreviewIfDirty() {
        int curSlot = VsScreen.activeSlotId();
        long at = VsScreen.latestAt(curSlot);
        if (curSlot != lastRenderedSlot || at != lastRenderedAt) {
            refreshPreviewNow();
        }
    }

    private static void refreshPreviewNow() {
        if (preview == null) return;
        int curSlot = VsScreen.activeSlotId();
        long at = VsScreen.latestAt(curSlot);
        Bitmap b = VsScreen.preview(curSlot, pvW, pvH);
        if (b != null) {
            preview.setImageBitmap(b);
            if (previewPlaceholder != null) previewPlaceholder.setVisibility(View.GONE);
            lastRenderedSlot = curSlot;
            lastRenderedAt = at;
        }
    }

    private static void updateMiniBadge() {
        if (miniBadge == null) return;
        int cnt = VsScreen.slotCount();
        if (cnt > 1) {
            miniBadge.setText(String.valueOf(cnt));
            miniBadge.setVisibility(View.VISIBLE);
        } else {
            miniBadge.setVisibility(View.GONE);
        }
    }

    private static int dp(float v) { return UiStyle.dp(appCtx, v); }

    private static DisplayMetrics dm() {
        return appCtx.getResources().getDisplayMetrics();
    }

    /** 最小悬浮球：去掉一切深色厚边框，直接干净呈现应用圆角图标 + 轻描边在线绿点。 */
    private static void addMini() {
        try { if (miniView != null) { wm.removeView(miniView); miniView = null; miniBadge = null; } } catch (Throwable ignore) { }
        DisplayMetrics m = dm();
        final int boxSize = dp(52);
        final int iconSize = dp(46);

        FrameLayout wrap = new FrameLayout(appCtx);
        wrap.setBackground(null);

        ImageView iv = new ImageView(appCtx);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setBackground(null);
        try {
            Drawable appIcon = appCtx.getPackageManager().getApplicationIcon(appCtx.getPackageName());
            if (appIcon != null) iv.setImageDrawable(appIcon);
        } catch (Throwable ignore) {
            iv.setImageResource(android.R.drawable.ic_menu_view);
        }
        iv.setElevation(dp(4));
        FrameLayout.LayoutParams ivLp = new FrameLayout.LayoutParams(iconSize, iconSize);
        ivLp.gravity = Gravity.CENTER;
        wrap.addView(iv, ivLp);

        // Crisp emerald live dot with subtle clean light ring (no dark/black stroke)
        View dot = new View(appCtx);
        dot.setBackground(UiStyle.rounded(appCtx, UiStyle.SUCCESS, 99, 0xCCFFFFFF, 1.4f));
        dot.setElevation(dp(5));
        FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(dp(10), dp(10));
        dotLp.gravity = Gravity.TOP | Gravity.END;
        dotLp.topMargin = dp(2);
        dotLp.rightMargin = dp(2);
        wrap.addView(dot, dotLp);

        // Multi-VD count badge (shown only when >1 virtual displays are active)
        TextView badge = new TextView(appCtx);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        badge.setTypeface(UiStyle.medium());
        badge.setTextColor(0xFFFFFFFF);
        badge.setGravity(Gravity.CENTER);
        badge.setIncludeFontPadding(false);
        badge.setBackground(UiStyle.rounded(appCtx, 0xE63B82F6, 99, 0xCCFFFFFF, 1f));
        badge.setElevation(dp(5));
        badge.setVisibility(View.GONE);
        FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(dp(16), dp(16));
        bLp.gravity = Gravity.BOTTOM | Gravity.END;
        bLp.bottomMargin = dp(1);
        bLp.rightMargin = dp(1);
        wrap.addView(badge, bLp);
        miniBadge = badge;
        updateMiniBadge();

        wrap.setClickable(true);
        wrap.setOnTouchListener(new View.OnTouchListener() {
            float dRx, dRy; int sx, sy; boolean moved;
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        dRx = e.getRawX(); dRy = e.getRawY();
                        sx = lp.x; sy = lp.y; moved = false;
                        v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(80).start();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) (e.getRawX() - dRx), dy = (int) (e.getRawY() - dRy);
                        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) moved = true;
                        if (moved) {
                            DisplayMetrics dm0 = dm();
                            lp.x = Math.max(dp(4), Math.min(dm0.widthPixels - boxSize - dp(4), sx + dx));
                            lp.y = Math.max(dp(48), Math.min(dm0.heightPixels - boxSize - dp(64), sy + dy));
                            savedMiniX = lp.x; savedMiniY = lp.y;
                            try { wm.updateViewLayout(v, lp); } catch (Throwable ignore) { }
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                        if (!moved && e.getActionMasked() == MotionEvent.ACTION_UP) {
                            expand();
                        } else if (moved) {
                            snapMiniToEdge(v, boxSize);
                        }
                        return true;
                }
                return false;
            }
        });

        WindowManager.LayoutParams l = new WindowManager.LayoutParams();
        l.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        l.format = PixelFormat.TRANSLUCENT;
        l.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        l.gravity = Gravity.TOP | Gravity.START;
        l.width = boxSize;
        l.height = boxSize;
        if (savedMiniX < 0 || savedMiniY < 0) {
            savedMiniX = m.widthPixels - boxSize - dp(10);
            savedMiniY = Math.round(m.heightPixels * 0.36f);
        }
        l.x = savedMiniX;
        l.y = savedMiniY;
        wm.addView(wrap, l);
        miniView = wrap;
        lp = l;
    }

    private static void snapMiniToEdge(final View v, final int boxSize) {
        try {
            DisplayMetrics m = dm();
            int edge = dp(10);
            int targetX = (lp.x + boxSize / 2 < m.widthPixels / 2)
                    ? edge
                    : (m.widthPixels - boxSize - edge);
            final int startX = lp.x;
            ValueAnimator va = ValueAnimator.ofInt(startX, targetX);
            va.setDuration(220);
            va.setInterpolator(new DecelerateInterpolator(1.6f));
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator anim) {
                    if (miniView != v || lp == null) return;
                    lp.x = ((Integer) anim.getAnimatedValue()).intValue();
                    savedMiniX = lp.x;
                    try { wm.updateViewLayout(v, lp); } catch (Throwable ignore) { }
                }
            });
            va.start();
        } catch (Throwable ignore) { }
    }

    private static void styleChip(TextView t, boolean accent, boolean danger) {
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        t.setTypeface(UiStyle.medium());
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setIncludeFontPadding(false);
        t.setPadding(dp(4), dp(6), dp(4), dp(6));
        if (danger) {
            t.setTextColor(UiStyle.DANGER);
            t.setBackground(UiStyle.rippleRounded(appCtx, UiStyle.DANGER_SOFT, 10, UiStyle.DANGER_STROKE, 0.8f));
        } else if (accent) {
            t.setTextColor(UiStyle.ACCENT_TEXT);
            t.setBackground(UiStyle.rippleRounded(appCtx, UiStyle.ACCENT_SOFT, 10, UiStyle.ACCENT_STROKE, 0.8f));
        } else {
            t.setTextColor(UiStyle.TEXT_PRIMARY);
            t.setBackground(UiStyle.rippleRounded(appCtx, 0x1EFFFFFF, 10, 0x22FFFFFF, 0.8f));
        }
    }

    private static void updateRealBtn(boolean pulled) {
        if (bReal == null) return;
        bReal.setText(pulled ? "回屏" : "真屏");
        styleChip(bReal, pulled, false);
    }

    /** 重建多虚屏原位切换条（仅在 >1 个虚屏时显示，点击直接原位换图，无闪烁）。 */
    private static void rebuildSlotBar() {
        if (slotBar == null) return;
        slotBar.removeAllViews();
        List<Integer> ids = VsScreen.slotIds();
        if (ids.size() <= 1) {
            slotBar.setVisibility(View.GONE);
            return;
        }
        slotBar.setVisibility(View.VISIBLE);
        int active = VsScreen.activeSlotId();
        for (int i = 0; i < ids.size(); i++) {
            final int sid = ids.get(i).intValue();
            boolean sel = (sid == active);
            TextView tab = new TextView(appCtx);
            tab.setText("屏" + sid);
            styleChip(tab, sel, false);
            tab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            tab.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    VsScreen.switchSlot(sid, -1);
                }
            });
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, dp(24), 1f);
            if (i > 0) tlp.leftMargin = dp(4);
            slotBar.addView(tab, tlp);
        }
    }

    private static void expand() {
        try {
            if (miniView != null) { wm.removeView(miniView); miniView = null; miniBadge = null; }
            DisplayMetrics m = dm();
            int ratioW = VsScreen.screenW() > 0 ? VsScreen.screenW() : m.widthPixels;
            int ratioH = VsScreen.screenH() > 0 ? VsScreen.screenH() : m.heightPixels;
            final int pad = dp(6);
            final int winW = Math.min(dp(224), Math.round(m.widthPixels * 0.50f));
            pvW = winW - pad * 2;
            pvH = Math.round(pvW * ratioH / (float) Math.max(1, ratioW));
            int maxPvH = Math.round(m.heightPixels * 0.56f);
            if (pvH > maxPvH) {
                pvH = maxPvH;
                pvW = Math.round(pvH * ratioW / (float) Math.max(1, ratioH));
            }
            final int finalWinW = pvW + pad * 2;
            final int barH = dp(46);
            final int winH = pvH + barH + pad * 2;

            final LinearLayout root = new LinearLayout(appCtx);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackground(UiStyle.rounded(appCtx, UiStyle.BG_FLOAT, 22, 0x30FFFFFF, 1f));
            root.setPadding(pad, dp(6), pad, pad);
            root.setElevation(dp(10));

            LinearLayout chrome = new LinearLayout(appCtx);
            chrome.setOrientation(LinearLayout.VERTICAL);
            chrome.setOnTouchListener(new View.OnTouchListener() {
                float dRx, dRy; int sx, sy; boolean dragging;
                @Override public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            dRx = e.getRawX(); dRy = e.getRawY();
                            sx = lp.x; sy = lp.y; dragging = false; return true;
                        case MotionEvent.ACTION_MOVE: {
                            int dx = (int) (e.getRawX() - dRx), dy = (int) (e.getRawY() - dRy);
                            if (Math.abs(dx) > dp(4) || Math.abs(dy) > dp(4)) dragging = true;
                            if (dragging) {
                                DisplayMetrics dm0 = dm();
                                lp.x = Math.max(dp(4), Math.min(dm0.widthPixels - finalWinW - dp(4), sx + dx));
                                lp.y = Math.max(dp(40), Math.min(dm0.heightPixels - winH - dp(40), sy + dy));
                                savedWinX = lp.x; savedWinY = lp.y;
                                try { wm.updateViewLayout(root, lp); } catch (Throwable ignore) { }
                            }
                            return true;
                        }
                    }
                    return false;
                }
            });

            View grabber = new View(appCtx);
            grabber.setBackground(UiStyle.rounded(appCtx, 0x48FFFFFF, 99, 0, 0));
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(dp(30), dp(3.5f));
            glp.gravity = Gravity.CENTER_HORIZONTAL;
            glp.bottomMargin = dp(6);
            chrome.addView(grabber, glp);

            LinearLayout bar = new LinearLayout(appCtx);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);

            bReal = new TextView(appCtx);
            updateRealBtn(VsScreen.pulled);
            bReal.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    new Thread(new Runnable() { public void run() {
                        if (VsScreen.pulled) VsScreen.moveTask(0, VsScreen.displayId());
                        else VsScreen.moveTask(VsScreen.displayId(), 0);
                    } }).start();
                }
            });

            TextView bTask = new TextView(appCtx);
            styleChip(bTask, false, false);
            bTask.setText("任务");
            bTask.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showTaskList(); }
            });

            TextView bMin = new TextView(appCtx);
            styleChip(bMin, false, false);
            bMin.setText("缩小");
            bMin.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { collapse(); }
            });

            TextView bClose = new TextView(appCtx);
            styleChip(bClose, false, true);
            bClose.setText("关闭");
            bClose.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { closeAll(); }
            });

            int chipH = dp(30);
            LinearLayout.LayoutParams bp1 = new LinearLayout.LayoutParams(0, chipH, 1f); bp1.rightMargin = dp(4);
            LinearLayout.LayoutParams bp2 = new LinearLayout.LayoutParams(0, chipH, 1f); bp2.rightMargin = dp(4);
            LinearLayout.LayoutParams bp3 = new LinearLayout.LayoutParams(0, chipH, 1f); bp3.rightMargin = dp(4);
            LinearLayout.LayoutParams bp4 = new LinearLayout.LayoutParams(0, chipH, 1f);

            bar.addView(bReal, bp1);
            bar.addView(bTask, bp2);
            bar.addView(bMin, bp3);
            bar.addView(bClose, bp4);

            chrome.addView(bar, new LinearLayout.LayoutParams(MATCH, WRAP));

            slotBar = new LinearLayout(appCtx);
            slotBar.setOrientation(LinearLayout.HORIZONTAL);
            slotBar.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(MATCH, WRAP);
            sblp.topMargin = dp(5);
            chrome.addView(slotBar, sblp);
            rebuildSlotBar();

            LinearLayout.LayoutParams crlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            crlp.bottomMargin = dp(6);
            root.addView(chrome, crlp);

            FrameLayout pvFrame = new FrameLayout(appCtx);
            pvFrame.setBackground(UiStyle.rounded(appCtx, 0xFF1B1D24, 16, 0x1AFFFFFF, 0.8f));
            UiStyle.clipRounded(pvFrame, UiStyle.dpf(appCtx, 16));

            previewPlaceholder = new TextView(appCtx);
            previewPlaceholder.setText("虚拟屏画面同步中…");
            previewPlaceholder.setTextColor(UiStyle.TEXT_MUTED);
            previewPlaceholder.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            previewPlaceholder.setGravity(Gravity.CENTER);
            pvFrame.addView(previewPlaceholder, new FrameLayout.LayoutParams(MATCH, MATCH));

            preview = new ImageView(appCtx);
            preview.setScaleType(ImageView.ScaleType.FIT_XY);
            preview.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = e.getX(); downY = e.getY(); return true;
                        case MotionEvent.ACTION_UP: {
                            float dx = e.getX() - downX, dy = e.getY() - downY;
                            if (Math.abs(dx) < dp(6) && Math.abs(dy) < dp(6)) tapAt(downX, downY);
                            else swipeAt(downX, downY, e.getX(), e.getY());
                            return true;
                        }
                    }
                    return false;
                }
            });
            pvFrame.addView(preview, new FrameLayout.LayoutParams(MATCH, MATCH));
            root.addView(pvFrame, new LinearLayout.LayoutParams(pvW, pvH));

            // Immediately paint cached frame BEFORE addView so there is zero dark/blank placeholder flash!
            lastRenderedSlot = -1;
            lastRenderedAt = -1L;
            refreshPreviewNow();

            WindowManager.LayoutParams l = new WindowManager.LayoutParams();
            l.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            l.format = PixelFormat.TRANSLUCENT;
            l.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
            l.gravity = Gravity.TOP | Gravity.START;
            l.width = finalWinW;
            l.height = WRAP;
            if (savedWinX < 0 || savedWinY < 0) {
                savedWinX = dp(10);
                savedWinY = Math.round(m.heightPixels * 0.14f);
            }
            l.x = Math.max(dp(4), Math.min(m.widthPixels - finalWinW - dp(4), savedWinX));
            l.y = Math.max(dp(44), Math.min(m.heightPixels - winH - dp(44), savedWinY));
            wm.addView(root, l);
            winRoot = root;
            lp = l;
            expanded = true;
        } catch (Throwable t) {
            Log.w("AmooLsp", "FloatWin.expand: " + t);
        }
    }

    private static void collapse() {
        try { if (listView != null) { wm.removeView(listView); listView = null; } } catch (Throwable ignore) { }
        try { if (winRoot != null) { wm.removeView(winRoot); winRoot = null; } } catch (Throwable ignore) { }
        preview = null; previewPlaceholder = null; bReal = null; slotBar = null; expanded = false;
        try { addMini(); } catch (Throwable ignore) { }
    }

    private static void removeList() {
        try { if (listView != null) { wm.removeView(listView); listView = null; } } catch (Throwable ignore) { }
    }

    private static void showTaskList() {
        try {
            if (listView != null) { removeList(); return; }
            DisplayMetrics m = dm();
            PackageManager pm = appCtx.getPackageManager();
            List<String> pk = VsScreen.tasksOnAllVirtuals();

            LinearLayout ll = new LinearLayout(appCtx);
            ll.setOrientation(LinearLayout.VERTICAL);
            ll.setBackground(UiStyle.rounded(appCtx, UiStyle.BG_SHEET, 20, 0x2EFFFFFF, 1f));
            ll.setPadding(dp(12), dp(12), dp(12), dp(12));
            ll.setElevation(dp(12));

            LinearLayout head = new LinearLayout(appCtx);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);

            TextView tt = new TextView(appCtx);
            tt.setText("虚拟屏任务 (" + VsScreen.slotCount() + "屏)");
            tt.setTextColor(UiStyle.TEXT_PRIMARY);
            tt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            tt.setTypeface(UiStyle.medium());
            head.addView(tt, new LinearLayout.LayoutParams(0, WRAP, 1f));

            ImageView closeBtn = new ImageView(appCtx);
            closeBtn.setScaleType(ImageView.ScaleType.CENTER);
            closeBtn.setImageDrawable(UiStyle.icon(appCtx, UiStyle.ICON_CLOSE, UiStyle.TEXT_SECONDARY, 14));
            closeBtn.setBackground(UiStyle.rippleRounded(appCtx, 0x1AFFFFFF, 99, 0, 0));
            closeBtn.setClickable(true);
            closeBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { removeList(); }
            });
            head.addView(closeBtn, new LinearLayout.LayoutParams(dp(26), dp(26)));

            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(MATCH, WRAP);
            hlp.bottomMargin = dp(8);
            ll.addView(head, hlp);

            if (pk.isEmpty()) {
                TextView e = new TextView(appCtx);
                e.setText("当前没有运行中的任务");
                e.setTextColor(UiStyle.TEXT_MUTED);
                e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                e.setGravity(Gravity.CENTER);
                e.setPadding(dp(8), dp(14), dp(8), dp(14));
                ll.addView(e, new LinearLayout.LayoutParams(MATCH, WRAP));
            } else {
                for (int i = 0; i < pk.size(); i++) {
                    final String p = pk.get(i);
                    String appLabel = p;
                    Drawable appIcon = null;
                    try {
                        ApplicationInfo ai = pm.getApplicationInfo(p, 0);
                        CharSequence cs = pm.getApplicationLabel(ai);
                        if (cs != null && cs.length() > 0) appLabel = cs.toString();
                        appIcon = pm.getApplicationIcon(ai);
                    } catch (Throwable ignore) { }

                    LinearLayout row = new LinearLayout(appCtx);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setBackground(UiStyle.rippleRounded(appCtx, UiStyle.BG_CARD_ALT, 13, UiStyle.STROKE_CARD, 0.8f));
                    row.setPadding(dp(10), dp(9), dp(10), dp(9));
                    row.setClickable(true);
                    row.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            new Thread(new Runnable() { public void run() { VsScreen.moveTaskByPkg(p, 0); } }).start();
                            removeList();
                        }
                    });

                    if (appIcon != null) {
                        ImageView ic = new ImageView(appCtx);
                        ic.setImageDrawable(appIcon);
                        ic.setScaleType(ImageView.ScaleType.CENTER_CROP);
                        UiStyle.clipRounded(ic, UiStyle.dpf(appCtx, 7));
                        LinearLayout.LayoutParams iclp = new LinearLayout.LayoutParams(dp(26), dp(26));
                        iclp.rightMargin = dp(9);
                        row.addView(ic, iclp);
                    }

                    LinearLayout texts = new LinearLayout(appCtx);
                    texts.setOrientation(LinearLayout.VERTICAL);
                    TextView name = new TextView(appCtx);
                    name.setText(appLabel);
                    name.setTextColor(UiStyle.TEXT_PRIMARY);
                    name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                    name.setTypeface(UiStyle.medium());
                    name.setSingleLine(true);
                    name.setEllipsize(TextUtils.TruncateAt.END);
                    texts.addView(name);

                    if (!appLabel.equals(p)) {
                        TextView sub = new TextView(appCtx);
                        sub.setText(p);
                        sub.setTextColor(UiStyle.TEXT_MUTED);
                        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                        sub.setSingleLine(true);
                        sub.setEllipsize(TextUtils.TruncateAt.END);
                        texts.addView(sub);
                    }
                    row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));

                    ImageView ch = new ImageView(appCtx);
                    ch.setImageDrawable(UiStyle.icon(appCtx, UiStyle.ICON_CHEVRON_RIGHT, UiStyle.ACCENT_TEXT, 14));
                    LinearLayout.LayoutParams chlp = new LinearLayout.LayoutParams(dp(14), dp(14));
                    chlp.leftMargin = dp(6);
                    row.addView(ch, chlp);

                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(MATCH, WRAP);
                    if (i > 0) rlp.topMargin = dp(6);
                    ll.addView(row, rlp);
                }
            }

            int cardW = Math.min(dp(208), Math.round(m.widthPixels * 0.48f));
            int winX = lp != null ? lp.x : dp(10);
            int winY = lp != null ? lp.y : dp(120);
            int winWidth = lp != null && lp.width > 0 ? lp.width : dp(210);
            int xRight = winX + winWidth + dp(8);
            int xLeft = winX - cardW - dp(8);
            int targetX;
            if (xRight + cardW <= m.widthPixels - dp(8)) targetX = xRight;
            else if (xLeft >= dp(8)) targetX = xLeft;
            else targetX = Math.max(dp(8), (m.widthPixels - cardW) / 2);

            WindowManager.LayoutParams l = new WindowManager.LayoutParams();
            l.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            l.format = PixelFormat.TRANSLUCENT;
            l.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            l.gravity = Gravity.TOP | Gravity.START;
            l.width = cardW;
            l.height = WRAP;
            l.x = targetX;
            l.y = Math.max(dp(48), winY);
            wm.addView(ll, l);
            listView = ll;
        } catch (Throwable t) { Log.w("AmooLsp", "FloatWin.taskList: " + t); }
    }

    private static void closeAll() {
        new Thread(new Runnable() { public void run() {
            try { VsScreen.closeAll(); } catch (Throwable ignore) { }
            try { hide(); } catch (Throwable ignore) { }
        } }).start();
    }

    static void toggle() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            new Handler(Looper.getMainLooper()).post(new Runnable() { public void run() { toggle(); } });
            return;
        }
        if (expanded) collapse(); else expand();
    }

    static void hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            new Handler(Looper.getMainLooper()).post(new Runnable() { public void run() { hide(); } });
            return;
        }
        hideOnMain();
    }

    private static synchronized void hideOnMain() {
        try { if (h != null && tick != null) h.removeCallbacks(tick); } catch (Throwable ignore) { }
        removeList();
        try { if (miniView != null) { wm.removeView(miniView); miniView = null; miniBadge = null; } } catch (Throwable ignore) { }
        try { if (winRoot != null) { wm.removeView(winRoot); winRoot = null; } } catch (Throwable ignore) { }
        preview = null; previewPlaceholder = null; bReal = null; slotBar = null;
        shown = false; expanded = false;
    }

    private static void tapAt(float x, float y) {
        final int w = VsScreen.screenW(), hh = VsScreen.screenH();
        if (w <= 0 || hh <= 0) return;
        final int px = Math.round(x * w / Math.max(1, pvW));
        final int py = Math.round(y * hh / Math.max(1, pvH));
        new Thread(new Runnable() { public void run() {
            VsScreen.input("tap", String.valueOf(px), String.valueOf(py));
        } }).start();
    }

    private static void swipeAt(float x1, float y1, float x2, float y2) {
        final int w = VsScreen.screenW(), hh = VsScreen.screenH();
        if (w <= 0 || hh <= 0) return;
        final int ax = Math.round(x1 * w / Math.max(1, pvW));
        final int ay = Math.round(y1 * hh / Math.max(1, pvH));
        final int bx = Math.round(x2 * w / Math.max(1, pvW));
        final int by = Math.round(y2 * hh / Math.max(1, pvH));
        new Thread(new Runnable() { public void run() {
            VsScreen.input("swipe", String.valueOf(ax), String.valueOf(ay),
                    String.valueOf(bx), String.valueOf(by), "300");
        } }).start();
    }
}

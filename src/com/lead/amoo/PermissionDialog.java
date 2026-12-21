package com.lead.amoo;

import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 悬浮窗审批卡片（Obsidian Glass 风格）：
 * 在 com.lead.amoo 进程弹出 TYPE_APPLICATION_OVERLAY 确认卡片，供用户选择 拒绝 / 本类免问 / 允许本次。
 */
final class PermissionDialog {
    private static final String TAG = "AmooPermDialog";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long PROMPT_TIMEOUT_SEC = 60L;

    private PermissionDialog() { }

    /**
     * @return 1 = allow once, 2 = allow category for session, 0 = user denied, -1 = timeout, -2 = headless/no overlay
     */
    static int promptUserOverlay(final Context ctx, final String mode, final String toolName,
                                 final String argsJson, final PermissionGate.PolicyResult pr) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) return -2;
            if (!Settings.canDrawOverlays(ctx)) return -2;
        } catch (Throwable ignore) { }

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger result = new AtomicInteger(-1);
        final String preview = PermissionGate.buildPreviewText(toolName, argsJson);
        final WindowManager wm = (WindowManager) ctx.getApplicationContext().getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return -2;

        final View[] holder = new View[1];
        try {
            FloatWin.setAttention(ctx, "approval", "等待权限审批",
                    PermissionGate.friendlyToolTitle(toolName), false, null, null);
        } catch (Throwable ignore) { }
        MAIN.post(new Runnable() {
            @Override public void run() {
                try {
                    Context appCtx = ctx.getApplicationContext();
                    LinearLayout card = new LinearLayout(appCtx);
                    card.setOrientation(LinearLayout.VERTICAL);
                    card.setBackground(UiStyle.rounded(appCtx, 0xF5191A1E, 24, 0x30FFFFFF, 1f));
                    int p = UiStyle.dp(appCtx, 18);
                    card.setPadding(p, UiStyle.dp(appCtx, 16), p, UiStyle.dp(appCtx, 16));

                    LinearLayout top = new LinearLayout(appCtx);
                    top.setOrientation(LinearLayout.HORIZONTAL);
                    top.setGravity(Gravity.CENTER_VERTICAL);
                    boolean highRisk = PermissionGate.RISK_EXEC.equals(pr.risk);
                    TextView riskBadge = UiStyle.pillBadge(appCtx,
                            PermissionGate.riskLabel(pr.risk),
                            highRisk ? 0xFFFFB4A2 : UiStyle.ACCENT_TEXT,
                            highRisk ? 0x29FF6B6B : UiStyle.ACCENT_SOFT,
                            highRisk ? 0x55FF6B6B : UiStyle.ACCENT_STROKE);
                    top.addView(riskBadge);

                    View spacer = new View(appCtx);
                    top.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

                    TextView modeBadge = UiStyle.pillBadge(appCtx,
                            PermissionGate.modeLabel(mode) + " · 非Root",
                            UiStyle.TEXT_SECONDARY, 0x16FFFFFF, 0x20FFFFFF);
                    top.addView(modeBadge);
                    card.addView(top, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                    TextView title = new TextView(appCtx);
                    title.setText("请求批准 · " + PermissionGate.friendlyToolTitle(toolName));
                    title.setTextColor(UiStyle.TEXT_PRIMARY);
                    title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
                    title.setTypeface(Typeface.DEFAULT_BOLD);
                    LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    tlp.topMargin = UiStyle.dp(appCtx, 10);
                    card.addView(title, tlp);

                    TextView why = new TextView(appCtx);
                    why.setText(pr.reason);
                    why.setTextColor(UiStyle.TEXT_SECONDARY);
                    why.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                    LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    wlp.topMargin = UiStyle.dp(appCtx, 4);
                    card.addView(why, wlp);

                    TextView box = new TextView(appCtx);
                    box.setText(preview);
                    box.setTextColor(0xFFEAECEF);
                    box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                    box.setTypeface(Typeface.MONOSPACE);
                    box.setMaxLines(6);
                    box.setEllipsize(TextUtils.TruncateAt.END);
                    box.setBackground(UiStyle.rounded(appCtx, 0xFF101114, 14, 0x1EFFFFFF, 0.8f));
                    int bp = UiStyle.dp(appCtx, 12);
                    box.setPadding(bp, UiStyle.dp(appCtx, 10), bp, UiStyle.dp(appCtx, 10));
                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    blp.topMargin = UiStyle.dp(appCtx, 10);
                    card.addView(box, blp);

                    LinearLayout btns = new LinearLayout(appCtx);
                    btns.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams bRowLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    bRowLp.topMargin = UiStyle.dp(appCtx, 14);

                    TextView denyBtn = actionBtn(appCtx, "拒绝", 0xFFFF8E8E, 0x1EFF5C5C, 0x38FF5C5C);
                    denyBtn.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            result.set(0);
                            removeViewQuiet(wm, holder[0]);
                            latch.countDown();
                        }
                    });
                    LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(0, UiStyle.dp(appCtx, 42), 0.9f);
                    dLp.rightMargin = UiStyle.dp(appCtx, 6);
                    btns.addView(denyBtn, dLp);

                    TextView sessBtn = actionBtn(appCtx, "本类免问", UiStyle.TEXT_PRIMARY, 0x1CFFFFFF, 0x26FFFFFF);
                    sessBtn.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            result.set(2);
                            removeViewQuiet(wm, holder[0]);
                            latch.countDown();
                        }
                    });
                    LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, UiStyle.dp(appCtx, 42), 1.05f);
                    sLp.rightMargin = UiStyle.dp(appCtx, 6);
                    btns.addView(sessBtn, sLp);

                    TextView okBtn = actionBtn(appCtx, "允许本次", UiStyle.ACCENT_DARK, UiStyle.ACCENT, 0);
                    okBtn.setTypeface(Typeface.DEFAULT_BOLD);
                    okBtn.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            result.set(1);
                            removeViewQuiet(wm, holder[0]);
                            latch.countDown();
                        }
                    });
                    LinearLayout.LayoutParams oLp = new LinearLayout.LayoutParams(0, UiStyle.dp(appCtx, 42), 1.05f);
                    btns.addView(okBtn, oLp);
                    card.addView(btns, bRowLp);

                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            (int) (appCtx.getResources().getDisplayMetrics().widthPixels * 0.92f),
                            WindowManager.LayoutParams.WRAP_CONTENT,
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                    | WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                            PixelFormat.TRANSLUCENT);
                    lp.dimAmount = 0.45f;
                    lp.gravity = Gravity.CENTER;
                    holder[0] = card;
                    wm.addView(card, lp);
                } catch (Throwable t) {
                    Log.w(TAG, "showApprovalOverlay err: " + t);
                    result.set(-2);
                    latch.countDown();
                }
            }
        });

        try {
            boolean done = latch.await(PROMPT_TIMEOUT_SEC, TimeUnit.SECONDS);
            if (!done) {
                result.compareAndSet(-1, -1);
                MAIN.post(new Runnable() {
                    @Override public void run() { removeViewQuiet(wm, holder[0]); }
                });
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            MAIN.post(new Runnable() {
                @Override public void run() { removeViewQuiet(wm, holder[0]); }
            });
            return 0;
        } finally {
            try { FloatWin.clearAttention(); } catch (Throwable ignore) { }
        }
        return result.get();
    }

    private static TextView actionBtn(Context c, String label, int textColor, int bgColor, int strokeColor) {
        TextView tv = new TextView(c);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tv.setTypeface(UiStyle.medium());
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(UiStyle.rippleRounded(c, bgColor, 14, strokeColor, strokeColor == 0 ? 0f : 0.8f));
        tv.setClickable(true);
        return tv;
    }

    private static void removeViewQuiet(WindowManager wm, View v) {
        if (wm == null || v == null) return;
        try { wm.removeViewImmediate(v); } catch (Throwable ignore) { }
    }
}

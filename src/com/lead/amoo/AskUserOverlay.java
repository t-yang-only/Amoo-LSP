package com.lead.amoo;

import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Amoo 不在前台时的 Obsidian Glass 悬浮交互选项卡片回退（支持单选 / 多选 / 自定义回复）。
 */
final class AskUserOverlay {
    private static final String TAG = "AmooAskOverlay";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private AskUserOverlay() { }

    static final class Handle {
        final WindowManager wm;
        volatile View view;
        Handle(WindowManager wm) { this.wm = wm; }
        void dismiss() {
            final View v = view;
            view = null;
            if (wm != null && v != null) {
                MAIN.post(new Runnable() {
                    @Override public void run() {
                        try { wm.removeViewImmediate(v); } catch (Throwable ignore) { }
                    }
                });
            }
        }
    }

    static Handle show(final Context ctx, final AskUserGate.PendingAsk pa) {
        if (ctx == null || pa == null || pa.specs.isEmpty()) return null;
        final WindowManager wm;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) return null;
            if (!Settings.canDrawOverlays(ctx)) return null;
            wm = (WindowManager) ctx.getApplicationContext().getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return null;
        } catch (Throwable ignore) { return null; }

        final Handle handle = new Handle(wm);
        final AskUserGate.QuestionSpec q0 = pa.specs.get(0);
        MAIN.post(new Runnable() {
            @Override public void run() {
                if (pa.answered || pa.cancelled) return;
                try {
                    final Context appCtx = ctx.getApplicationContext();
                    LinearLayout card = new LinearLayout(appCtx);
                    card.setOrientation(LinearLayout.VERTICAL);
                    card.setBackground(UiStyle.rounded(appCtx, 0xF716171B, 24, 0x2EFFFFFF, 1f));
                    int p = UiStyle.dp(appCtx, 18);
                    card.setPadding(p, UiStyle.dp(appCtx, 16), p, UiStyle.dp(appCtx, 16));

                    LinearLayout top = new LinearLayout(appCtx);
                    top.setOrientation(LinearLayout.HORIZONTAL);
                    top.setGravity(Gravity.CENTER_VERTICAL);
                    top.addView(UiStyle.pillBadge(appCtx, q0.multiSelect ? "多选提问" : "请选择",
                            UiStyle.ACCENT_TEXT, UiStyle.ACCENT_SOFT, UiStyle.ACCENT_STROKE));
                    View sp = new View(appCtx);
                    top.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
                    top.addView(UiStyle.pillBadge(appCtx, "不中断任务",
                            UiStyle.TEXT_SECONDARY, 0x16FFFFFF, 0x20FFFFFF));
                    card.addView(top, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                    TextView title = new TextView(appCtx);
                    title.setText(q0.question);
                    title.setTextColor(UiStyle.TEXT_PRIMARY);
                    title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
                    title.setTypeface(Typeface.DEFAULT_BOLD);
                    LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    tlp.topMargin = UiStyle.dp(appCtx, 10);
                    card.addView(title, tlp);

                    if (!q0.subtitle.isEmpty()) {
                        TextView sub = new TextView(appCtx);
                        sub.setText(q0.subtitle);
                        sub.setTextColor(UiStyle.TEXT_SECONDARY);
                        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        slp.topMargin = UiStyle.dp(appCtx, 4);
                        card.addView(sub, slp);
                    }

                    final Set<String> picked = new LinkedHashSet<String>();
                    ScrollView sv = new ScrollView(appCtx);
                    LinearLayout optBox = new LinearLayout(appCtx);
                    optBox.setOrientation(LinearLayout.VERTICAL);

                    for (int i = 0; i < q0.options.size(); i++) {
                        final String opt = q0.options.get(i);
                        final TextView row = new TextView(appCtx);
                        row.setText(opt);
                        row.setTextColor(UiStyle.TEXT_PRIMARY);
                        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                        row.setTypeface(UiStyle.medium());
                        row.setPadding(UiStyle.dp(appCtx, 14), UiStyle.dp(appCtx, 12),
                                UiStyle.dp(appCtx, 14), UiStyle.dp(appCtx, 12));
                        row.setBackground(UiStyle.rippleRounded(appCtx, 0x16FFFFFF, 14, 0x24FFFFFF, 0.9f));
                        row.setClickable(true);
                        row.setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                if (!q0.multiSelect) {
                                    JSONArray ans = new JSONArray();
                                    ans.put(opt);
                                    handle.dismiss();
                                    AskUserGate.onReply(pa.requestId, ans, false, "overlay_card");
                                } else {
                                    if (picked.contains(opt)) {
                                        picked.remove(opt);
                                        row.setTextColor(UiStyle.TEXT_PRIMARY);
                                        row.setBackground(UiStyle.rippleRounded(appCtx, 0x16FFFFFF, 14, 0x24FFFFFF, 0.9f));
                                    } else {
                                        picked.add(opt);
                                        row.setTextColor(UiStyle.ACCENT_TEXT);
                                        row.setBackground(UiStyle.rippleRounded(appCtx, UiStyle.ACCENT_SOFT, 14, UiStyle.ACCENT_STROKE, 1.2f));
                                    }
                                }
                            }
                        });
                        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        rlp.topMargin = UiStyle.dp(appCtx, 8);
                        optBox.addView(row, rlp);
                    }
                    sv.addView(optBox);
                    LinearLayout.LayoutParams svlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    svlp.topMargin = UiStyle.dp(appCtx, 6);
                    card.addView(sv, svlp);

                    final EditText customEt = new EditText(appCtx);
                    customEt.setHint("或输入其他回复…");
                    customEt.setHintTextColor(UiStyle.TEXT_HINT);
                    customEt.setTextColor(UiStyle.TEXT_PRIMARY);
                    customEt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                    customEt.setSingleLine(true);
                    customEt.setPadding(UiStyle.dp(appCtx, 12), UiStyle.dp(appCtx, 10),
                            UiStyle.dp(appCtx, 12), UiStyle.dp(appCtx, 10));
                    customEt.setBackground(UiStyle.inputBg(appCtx, 12));
                    UiStyle.styleCursor(appCtx, customEt);
                    LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    elp.topMargin = UiStyle.dp(appCtx, 10);
                    card.addView(customEt, elp);

                    LinearLayout btns = new LinearLayout(appCtx);
                    btns.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    blp.topMargin = UiStyle.dp(appCtx, 12);

                    TextView cancelBtn = new TextView(appCtx);
                    cancelBtn.setText("取消");
                    cancelBtn.setTextColor(UiStyle.DANGER);
                    cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                    cancelBtn.setTypeface(UiStyle.medium());
                    cancelBtn.setGravity(Gravity.CENTER);
                    cancelBtn.setBackground(UiStyle.rippleRounded(appCtx, UiStyle.DANGER_SOFT, 14, UiStyle.DANGER_STROKE, 0.8f));
                    cancelBtn.setClickable(true);
                    cancelBtn.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            handle.dismiss();
                            AskUserGate.onReply(pa.requestId, null, true, "overlay_cancel");
                        }
                    });
                    LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, UiStyle.dp(appCtx, 40), 0.9f);
                    cLp.rightMargin = UiStyle.dp(appCtx, 8);
                    btns.addView(cancelBtn, cLp);

                    TextView submitBtn = new TextView(appCtx);
                    submitBtn.setText(q0.multiSelect ? "确认选择" : "提交自定义回复");
                    submitBtn.setTextColor(UiStyle.ACCENT_DARK);
                    submitBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                    submitBtn.setTypeface(Typeface.DEFAULT_BOLD);
                    submitBtn.setGravity(Gravity.CENTER);
                    submitBtn.setBackground(UiStyle.rippleRounded(appCtx, UiStyle.ACCENT, 14, 0, 0));
                    submitBtn.setClickable(true);
                    submitBtn.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            JSONArray ans = new JSONArray();
                            for (String s : picked) ans.put(s);
                            String custom = customEt.getText() == null ? "" : customEt.getText().toString().trim();
                            if (!custom.isEmpty()) ans.put(custom);
                            if (ans.length() == 0 && !q0.options.isEmpty()) ans.put(q0.options.get(0));
                            handle.dismiss();
                            AskUserGate.onReply(pa.requestId, ans, false, "overlay_card");
                        }
                    });
                    btns.addView(submitBtn, new LinearLayout.LayoutParams(0, UiStyle.dp(appCtx, 40), 1.3f));
                    card.addView(btns, blp);

                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            (int) (appCtx.getResources().getDisplayMetrics().widthPixels * 0.92f),
                            WindowManager.LayoutParams.WRAP_CONTENT,
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                            PixelFormat.TRANSLUCENT);
                    lp.dimAmount = 0.45f;
                    lp.gravity = Gravity.CENTER;
                    handle.view = card;
                    wm.addView(card, lp);
                } catch (Throwable t) {
                    Log.w(TAG, "showOverlayChoiceCard err: " + t);
                }
            }
        });
        return handle;
    }
}

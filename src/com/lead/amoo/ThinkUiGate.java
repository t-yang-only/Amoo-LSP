package com.lead.amoo;

import android.content.Context;
import android.content.res.Resources;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 统一官方思考 UI：
 * 1. 用 Amoo 官方思考图标（R.drawable.ic_amoo_thinking）彻底替换蓝紫 DeepSeek 原子图标（ic_deep_thinking / ic_chat_loading_deepseek）；
 * 2. 消除流式期间「深度思考」与「正在思考中」双图标/双头同时出现；
 * 3. 流式与完成后的思考过程默认折叠（点击可手动展开/收起，尊重用户点击状态）；
 * 4. 终态下（无论单轮纯思考还是多步工具任务）统一走原生 y_0（已完成 Ns ›）折叠中间思考、过渡文本与步骤组，只把最终正文留在外部。
 */
final class ThinkUiGate {
    private static final String PKG = "com.stepos.ailauncher";
    private static final String C_RVH = "com.stepos.agentframework.chatui.viewholder.ReceiveTextViewHolder";
    private static final String C_MCC = "com.stepos.agentframework.chatui.view.MessageContentContainer";
    private static final String C_LOADING_ICON = "com.stepos.agentframework.chatui.view.p";
    private static final String C_P2 = "com.stepos.agentframework.chatui.P2";
    private static final String C_V2 = "com.stepos.agentframework.chatui.V2";

    private static volatile boolean installed;

    private static Field fClDeepThink;
    private static Field fTvDeepThink;
    private static Field fLlDeepThink;
    private static Field fIvExpand;
    private static Field fLoadingView;
    private static Field fMsgContainer;
    private static Field fShowToolExecuteView;

    private static Method mP2Id;
    private static Method mP2Parts;
    private static Method mP2Status;
    private static Method mP2SessionId;
    private static Method mL2Type;
    private static Method mL2Thinking;
    private static Method mL2ContentObj;
    private static Method mMccX0;
    private static Method mMccR1;
    private static Method mMccS0;
    private static Method mLoadingStop;

    private static volatile int sAmooThinkRes = -1;
    private static volatile int sDeepseekLoadingRes = -1;
    private static volatile int sCollapsedRes = -1;
    private static volatile int sExpandedRes = -1;
    private static volatile int sIvDeepThinkId = -1;
    private static volatile int sTvDeepThinkTitleId = -1;

    /** 记录用户手动展开/折叠某条消息思考区的状态，避免刷新冲掉用户操作。 */
    private static final Map<String, Boolean> USER_EXPAND = Collections.synchronizedMap(
            new LinkedHashMap<String, Boolean>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 64;
                }
            });

    /** 去重已捕获的官方 auto 完成回复（避免 RecyclerView 复用重复上报）。 */
    private static final Map<String, Boolean> CAPTURED_OFFICIAL = Collections.synchronizedMap(
            new LinkedHashMap<String, Boolean>(128, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 128;
                }
            });

    private ThinkUiGate() { }

    static void install(ClassLoader cl) {
        if (installed) return;
        installed = true;
        try {
            Class<?> rvhCls = Class.forName(C_RVH, false, cl);
            Class<?> mccCls = Class.forName(C_MCC, false, cl);
            Class<?> p2Cls = Class.forName(C_P2, false, cl);
            Class<?> v2Cls = Class.forName(C_V2, false, cl);

            fClDeepThink = field(rvhCls, "clDeepThinkResult");
            fTvDeepThink = field(rvhCls, "tvDeepThinkResult");
            fLlDeepThink = field(rvhCls, "llDeepThinking");
            fIvExpand = field(rvhCls, "ivExpand");
            fLoadingView = field(rvhCls, "loadingView");
            fMsgContainer = field(rvhCls, "messageContainer");
            fShowToolExecuteView = field(mccCls, "showToolExecuteView");

            mP2Id = method(p2Cls, "n");
            mP2Parts = method(p2Cls, "m");
            mP2Status = method(p2Cls, "y");
            try { mP2SessionId = method(p2Cls, "w"); } catch (Throwable ignore) { }
            mMccX0 = method(mccCls, "X0");
            mMccR1 = method(mccCls, "r1", p2Cls);
            mMccS0 = method(mccCls, "S0", p2Cls);

            Class<?> clvCls = Class.forName("com.stepos.agentframework.chatui.view.ChatLoadingView", false, cl);
            mLoadingStop = method(clvCls, "i");

            hookRvhCtor(rvhCls, v2Cls);
            hookRvhClick(rvhCls, p2Cls);
            hookRvhBind(rvhCls, p2Cls);
            hookLoadingIconResolver(cl);
            hookCotFold(mccCls, p2Cls);
            hookCotFoldViewReliability(cl);
            hookThinkingTextViewStyle(mccCls);

            XposedBridge.log("AmooThinkUi: installed");
        } catch (Throwable t) {
            Hook.log("ThinkUiGate.install", t);
        }
    }

    private static Field field(Class<?> c, String name) throws Throwable {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Method method(Class<?> c, String name, Class<?>... params) throws Throwable {
        Method m = c.getDeclaredMethod(name, params);
        m.setAccessible(true);
        return m;
    }

    private static void ensureResources(Context ctx) {
        if (ctx == null || sAmooThinkRes >= 0) return;
        try {
            Resources res = ctx.getResources();
            String pkg = ctx.getPackageName();
            if (pkg == null || pkg.isEmpty()) pkg = PKG;
            sAmooThinkRes = res.getIdentifier("ic_amoo_thinking", "drawable", pkg);
            if (sAmooThinkRes == 0) sAmooThinkRes = res.getIdentifier("ic_amoo_thinking", "drawable", PKG);
            sDeepseekLoadingRes = res.getIdentifier("ic_chat_loading_deepseek", "drawable", pkg);
            sCollapsedRes = res.getIdentifier("ic_mcp_collapsed", "drawable", pkg);
            sExpandedRes = res.getIdentifier("ic_mcp_expanded", "drawable", pkg);
            sIvDeepThinkId = res.getIdentifier("iv_deepthinking", "id", pkg);
            sTvDeepThinkTitleId = res.getIdentifier("tv_deep_thinking", "id", pkg);
        } catch (Throwable ignore) { }
    }

    private static volatile boolean sOrderLogged;

    /**
     * 确保「正在处理中 Ns」(loadingView) 始终显示在「思考过程 ›」(clDeepThinkResult) 上方。
     * 兼容 LinearLayout（调整子视图顺序）与 ConstraintLayout（交换纵向约束）。
     */
    private static void ensureLoadingAboveThinking(View loading, View clDeep) {
        if (loading == null || clDeep == null) return;
        try {
            if (!(loading.getParent() instanceof ViewGroup) || loading.getParent() != clDeep.getParent()) {
                if (!sOrderLogged) {
                    sOrderLogged = true;
                    XposedBridge.log("AmooThinkUi: layout diff parents load="
                            + (loading.getParent() == null ? "null" : loading.getParent().getClass().getName())
                            + " deep="
                            + (clDeep.getParent() == null ? "null" : clDeep.getParent().getClass().getName()));
                }
                return;
            }
            ViewGroup parent = (ViewGroup) loading.getParent();
            int loadIdx = parent.indexOfChild(loading);
            int deepIdx = parent.indexOfChild(clDeep);
            if (loadIdx < 0 || deepIdx < 0) return;

            if (!sOrderLogged) {
                sOrderLogged = true;
                XposedBridge.log("AmooThinkUi: layout parent=" + parent.getClass().getName()
                        + " loadIdx=" + loadIdx + " deepIdx=" + deepIdx);
            }

            String pName = parent.getClass().getName();
            if (parent instanceof android.widget.LinearLayout) {
                if (loadIdx > deepIdx) {
                    parent.removeView(loading);
                    parent.addView(loading, deepIdx);
                    parent.requestLayout();
                }
                return;
            }

            if (pName.contains("ConstraintLayout")) {
                ViewGroup.LayoutParams lLp = loading.getLayoutParams();
                ViewGroup.LayoutParams dLp = clDeep.getLayoutParams();
                if (lLp == null || dLp == null) return;
                Field fTopToTop = lLp.getClass().getField("topToTop");
                Field fTopToBottom = lLp.getClass().getField("topToBottom");
                Field fBottomToTop = lLp.getClass().getField("bottomToTop");
                Field fBottomToBottom = lLp.getClass().getField("bottomToBottom");
                int loadId = loading.getId();
                int deepId = clDeep.getId();
                if (loadId <= 0 || deepId <= 0) return;
                int lTopToBottom = fTopToBottom.getInt(lLp);
                int dTopToBottom = fTopToBottom.getInt(dLp);
                // If loading is currently anchored below clDeep, swap so loading anchors above clDeep
                if (lTopToBottom == deepId || (dTopToBottom != loadId && loadIdx > deepIdx)) {
                    int oldDeepTopToTop = fTopToTop.getInt(dLp);
                    int oldDeepTopToBottom = fTopToBottom.getInt(dLp);
                    fTopToTop.setInt(lLp, oldDeepTopToTop);
                    fTopToBottom.setInt(lLp, oldDeepTopToBottom);
                    fBottomToTop.setInt(lLp, -1);
                    fBottomToBottom.setInt(lLp, -1);

                    fTopToTop.setInt(dLp, -1);
                    fTopToBottom.setInt(dLp, loadId);
                    // Redirect any sibling anchored below loadingView to anchor below clDeepThinkResult instead
                    int cc = parent.getChildCount();
                    for (int i = 0; i < cc; i++) {
                        View ch = parent.getChildAt(i);
                        if (ch == null || ch == loading || ch == clDeep) continue;
                        ViewGroup.LayoutParams cLp = ch.getLayoutParams();
                        if (cLp == null) continue;
                        if (fTopToBottom.getInt(cLp) == loadId) {
                            fTopToBottom.setInt(cLp, deepId);
                            ch.setLayoutParams(cLp);
                        }
                    }
                    loading.setLayoutParams(lLp);
                    clDeep.setLayoutParams(dLp);
                    parent.requestLayout();
                }
                return;
            }

            if (loadIdx > deepIdx) {
                parent.removeView(loading);
                parent.addView(loading, deepIdx);
                parent.requestLayout();
            }
        } catch (Throwable t) {
            Hook.log("ThinkUiGate.ensureLoadingAboveThinking", t);
        }
    }

    private static void replaceDeepThinkIcon(View clDeepThink) {
        if (clDeepThink == null) return;
        Context ctx = clDeepThink.getContext();
        ensureResources(ctx);
        if (sIvDeepThinkId <= 0 || sAmooThinkRes <= 0) return;
        View ivRaw = clDeepThink.findViewById(sIvDeepThinkId);
        if (!(ivRaw instanceof ImageView)) return;
        ImageView iv = (ImageView) ivRaw;
        iv.setImageResource(sAmooThinkRes);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        ViewGroup.LayoutParams lp = iv.getLayoutParams();
        int sz = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 18f,
                ctx.getResources().getDisplayMetrics());
        if (lp != null && (lp.width != sz || lp.height != sz)) {
            lp.width = sz;
            lp.height = sz;
            iv.setLayoutParams(lp);
        }
    }

    private static void hookRvhCtor(Class<?> rvhCls, Class<?> v2Cls) {
        try {
            Constructor<?> ctor = rvhCls.getDeclaredConstructor(View.class, v2Cls);
            ctor.setAccessible(true);
            XposedBridge.hookMethod(ctor, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        View cl = (View) fClDeepThink.get(p.thisObject);
                        View loading = (View) fLoadingView.get(p.thisObject);
                        replaceDeepThinkIcon(cl);
                        ensureLoadingAboveThinking(loading, cl);
                        TextView tv = (TextView) fTvDeepThink.get(p.thisObject);
                        if (tv != null) {
                            tv.setTextColor(0xB3FFFFFF);
                            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                        }
                    } catch (Throwable ignore) { }
                }
            });
        } catch (Throwable t) {
            Hook.log("ThinkUiGate.hookRvhCtor", t);
        }
    }

    private static void hookRvhClick(Class<?> rvhCls, Class<?> p2Cls) {
        try {
            Method qm = rvhCls.getDeclaredMethod("Q", p2Cls, rvhCls, View.class);
            qm.setAccessible(true);
            final ThreadLocal<Boolean> tlWasVis = new ThreadLocal<Boolean>();
            XposedBridge.hookMethod(qm, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object p2 = p.args[0];
                        Object vh = p.args[1];
                        if (p2 == null || vh == null) return;
                        TextView tv = (TextView) fTvDeepThink.get(vh);
                        if (tv == null) return;
                        // Record state BEFORE ExtKt.n async collapse animation starts!
                        boolean wasVisible = tv.getVisibility() == View.VISIBLE;
                        tlWasVis.set(Boolean.valueOf(wasVisible));
                        String id = String.valueOf(mP2Id.invoke(p2));
                        USER_EXPAND.put(id, Boolean.valueOf(!wasVisible));
                    } catch (Throwable ignore) { }
                }

                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object vh = p.args[1];
                        Boolean wv = tlWasVis.get();
                        tlWasVis.remove();
                        if (vh == null || wv == null) return;
                        boolean wasVisible = wv.booleanValue();
                        TextView tv = (TextView) fTvDeepThink.get(vh);
                        ImageView ivExp = (ImageView) fIvExpand.get(vh);
                        if (tv == null) return;
                        ensureResources(tv.getContext());
                        if (wasVisible) {
                            // Ensure reliable collapse even if ExtKt.n animation is interrupted by streaming rebind
                            tv.animate().cancel();
                            tv.clearAnimation();
                            tv.setVisibility(View.GONE);
                            tv.setAlpha(1f);
                            ViewGroup.LayoutParams lp = tv.getLayoutParams();
                            if (lp != null) {
                                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                                tv.setLayoutParams(lp);
                            }
                            if (ivExp != null && sCollapsedRes > 0) ivExp.setImageResource(sCollapsedRes);
                        } else {
                            tv.animate().cancel();
                            tv.setVisibility(View.VISIBLE);
                            tv.setAlpha(1f);
                            if (ivExp != null && sExpandedRes > 0) ivExp.setImageResource(sExpandedRes);
                        }
                    } catch (Throwable ignore) { }
                }
            });
        } catch (Throwable t) {
            Hook.log("ThinkUiGate.hookRvhClick", t);
        }
    }

    /**
     * 彻底修复 CotFoldView (com.stepos.agentframework.chatui.view.y: 「已完成 Ns ›」) 展开后难以/无法折叠的问题：
     * 1. 原布局 ll_cot_fold_header 仅 wrap_content（约 138x60px），扩大为全宽 + 舒适上下点击热区；
     * 2. 长步骤列表（高度 > 2000px 或动画被打断）收起时取消残留动画并强制 GONE + 复位 WRAP_CONTENT；
     * 3. 展开卡片底部自动附带轻量「收起步骤 ∧」底栏，滚到几十步底部时无需滑回顶部也能一键折叠。
     */
    private static void hookCotFoldViewReliability(ClassLoader cl) {
        try {
            final Class<?> yCls = Class.forName("com.stepos.agentframework.chatui.view.y", false, cl);
            final Field fHeader = field(yCls, "headerLayout");
            final Field fCard = field(yCls, "cardLayout");
            final Field fExpandIcon = field(yCls, "expandIcon");
            final Field fIsExpand = field(yCls, "isExpand");
            final Method mSetExpand = method(yCls, "s", boolean.class, boolean.class);
            final String TAG_BOTTOM_COLLAPSE = "amoo_cot_bottom_collapse";

            Constructor<?> ctor = yCls.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            XposedBridge.hookMethod(ctor, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        final View self = (View) p.thisObject;
                        View header = (View) fHeader.get(self);
                        if (header != null) {
                            Context ctx = header.getContext();
                            int padV = UiStyle.dp(ctx, 8);
                            header.setPadding(header.getPaddingLeft(), padV, header.getPaddingRight(), padV);
                            ViewGroup.LayoutParams lp = header.getLayoutParams();
                            if (lp != null) {
                                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                                header.setLayoutParams(lp);
                            }
                        }
                    } catch (Throwable ignore) { }
                }
            });

            XposedBridge.hookMethod(mSetExpand, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        final View self = (View) p.thisObject;
                        final boolean wantExpand = Boolean.TRUE.equals(p.args[0]);
                        final View card = (View) fCard.get(self);
                        if (card != null) {
                            card.animate().cancel();
                            card.clearAnimation();
                        }
                        if (!wantExpand && card != null) {
                            int mh = card.getMeasuredHeight();
                            // Very tall expanded traces or unmeasured cards collapse directly without brittle ValueAnimator
                            if (mh <= 0 || mh > 2000) {
                                p.args[1] = Boolean.FALSE;
                            }
                        }
                    } catch (Throwable ignore) { }
                }

                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        final View self = (View) p.thisObject;
                        final boolean wantExpand = Boolean.TRUE.equals(p.args[0]);
                        final boolean animate = Boolean.TRUE.equals(p.args[1]);
                        final ViewGroup card = (ViewGroup) fCard.get(self);
                        final ImageView icon = (ImageView) fExpandIcon.get(self);
                        if (card == null) return;

                        if (wantExpand) {
                            // Add/ensure subtle bottom collapse button so long traces can collapse right from the bottom
                            View footer = card.findViewWithTag(TAG_BOTTOM_COLLAPSE);
                            if (footer == null) {
                                Context ctx = card.getContext();
                                TextView btn = new TextView(ctx);
                                btn.setTag(TAG_BOTTOM_COLLAPSE);
                                btn.setText("收起过程 ∧");
                                btn.setTextColor(0x99FFFFFF);
                                btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                                btn.setTypeface(UiStyle.medium());
                                btn.setGravity(android.view.Gravity.CENTER);
                                btn.setPadding(UiStyle.dp(ctx, 12), UiStyle.dp(ctx, 8), UiStyle.dp(ctx, 12), UiStyle.dp(ctx, 8));
                                btn.setBackground(UiStyle.rippleRounded(ctx, 0x10FFFFFF, 12, 0x14FFFFFF, 0.8f));
                                btn.setClickable(true);
                                btn.setOnClickListener(new View.OnClickListener() {
                                    @Override public void onClick(View v) {
                                        try { mSetExpand.invoke(self, Boolean.FALSE, Boolean.FALSE); }
                                        catch (Throwable ignore) { }
                                    }
                                });
                                android.widget.LinearLayout.LayoutParams flp = new android.widget.LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                                flp.topMargin = UiStyle.dp(ctx, 10);
                                flp.bottomMargin = UiStyle.dp(ctx, 4);
                                card.addView(btn, flp);
                            }
                        } else {
                            Runnable enforceCollapse = new Runnable() {
                                @Override public void run() {
                                    try {
                                        if (fIsExpand.getBoolean(self)) return;
                                        ViewGroup.LayoutParams lp = card.getLayoutParams();
                                        boolean needFix = card.getVisibility() != View.GONE
                                                || (lp != null && lp.height != ViewGroup.LayoutParams.WRAP_CONTENT)
                                                || card.getAlpha() != 1f
                                                || (icon != null && icon.getRotation() != 0f);
                                        if (!needFix) return;
                                        card.animate().cancel();
                                        card.setVisibility(View.GONE);
                                        if (lp != null && lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                                            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                                            card.setLayoutParams(lp);
                                        }
                                        card.setAlpha(1f);
                                        if (icon != null) icon.setRotation(0f);
                                        card.requestLayout();
                                    } catch (Throwable ignore) { }
                                }
                            };
                            if (!animate) enforceCollapse.run();
                            else self.postDelayed(enforceCollapse, 280L);
                        }
                    } catch (Throwable ignore) { }
                }
            });
            XposedBridge.log("AmooThinkUi: hooked CotFoldView(y) collapse guard");
        } catch (Throwable t) {
            Hook.log("ThinkUiGate.hookCotFoldView", t);
        }
    }

    private static void hookRvhBind(Class<?> rvhCls, Class<?> p2Cls) {
        XC_MethodHook syncHook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try {
                    if (p.args == null || p.args.length < 1 || p.args[0] == null) return;
                    syncThinkingUi(p.thisObject, p.args[0]);
                } catch (Throwable ignore) { }
            }
        };
        try {
            Method tm = rvhCls.getDeclaredMethod("T", p2Cls, int.class);
            tm.setAccessible(true);
            XposedBridge.hookMethod(tm, syncHook);
        } catch (Throwable t) {
            Hook.log("ThinkUiGate.hookT", t);
        }
        try {
            Method a0m = rvhCls.getDeclaredMethod("A0", p2Cls, int.class);
            a0m.setAccessible(true);
            XposedBridge.hookMethod(a0m, syncHook);
        } catch (Throwable t) {
            Hook.log("ThinkUiGate.hookA0", t);
        }
    }

    private static void syncThinkingUi(Object vh, Object p2) throws Throwable {
        captureOfficialAssistantReply(p2);
        View clDeep = (View) fClDeepThink.get(vh);
        TextView tvDeep = (TextView) fTvDeepThink.get(vh);
        ImageView ivExp = (ImageView) fIvExpand.get(vh);
        View loading = (View) fLoadingView.get(vh);
        Object mcc = fMsgContainer.get(vh);
        if (clDeep == null || tvDeep == null) return;

        replaceDeepThinkIcon(clDeep);
        ensureLoadingAboveThinking(loading, clDeep);
        ensureResources(clDeep.getContext());

        boolean hasCotFold = mcc != null && Boolean.TRUE.equals(mMccX0.invoke(mcc));
        if (hasCotFold) {
            if (clDeep.getVisibility() != View.GONE) clDeep.setVisibility(View.GONE);
            return;
        }

        PartStats st = inspectParts(p2);
        if (!st.hasThinking) {
            if (clDeep.getVisibility() != View.GONE) clDeep.setVisibility(View.GONE);
            return;
        }

        String msgId = String.valueOf(mP2Id.invoke(p2));
        String status = String.valueOf(mP2Status.invoke(p2));
        boolean isActive = "START".equals(status) || "REPLYING".equals(status) || "TOOL_EXECUTING".equals(status);

        // 1. 默认折叠思考过程，仅当用户手动点开该消息时保持展开
        boolean wantExpand = Boolean.TRUE.equals(USER_EXPAND.get(msgId));
        tvDeep.setVisibility(wantExpand ? View.VISIBLE : View.GONE);
        if (ivExp != null) {
            int arrowRes = wantExpand ? sExpandedRes : sCollapsedRes;
            if (arrowRes > 0) ivExp.setImageResource(arrowRes);
        }

        // 2. 更新思考标题文案与字号配色，贴合原生「已完成 / 已执行步骤」视觉体系
        View llDeep = (View) fLlDeepThink.get(vh);
        TextView titleTv = null;
        if (sTvDeepThinkTitleId > 0) {
            View tRaw = clDeep.findViewById(sTvDeepThinkTitleId);
            if (tRaw instanceof TextView) titleTv = (TextView) tRaw;
        }
        if (titleTv != null) {
            if (isActive && !st.hasText && !st.hasTool) {
                titleTv.setText("正在思考");
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
                titleTv.setTextColor(0xD9FFFFFF);
            } else if (isActive && st.hasTool) {
                titleTv.setText("思考过程");
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                titleTv.setTextColor(0x99FFFFFF);
            } else {
                titleTv.setText("已深度思考");
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
                titleTv.setTextColor(0xCCFFFFFF);
            }
        }

        // 3. 消除双思考图标/双状态栏，并同步调整标题左间距避免隐藏图标后错位 10dp：
        //    - 无工具活跃思考阶段：隐藏底部 loadingView，顶部仅保留一个官方橙球「正在思考 ›」
        //    - 工具执行活跃阶段：保留底部官方橙球动画「正在处理中 Ns」，隐藏顶部图标仅保留左对齐「思考过程 ›」
        View ivDeep = sIvDeepThinkId > 0 ? clDeep.findViewById(sIvDeepThinkId) : null;
        boolean showTopIcon;
        if (isActive && !st.hasTool) {
            showTopIcon = true;
            if (loading != null && loading.getVisibility() != View.GONE) {
                try { mLoadingStop.invoke(loading); } catch (Throwable ignore) { }
                loading.setVisibility(View.GONE);
            }
        } else if (isActive && st.hasTool) {
            showTopIcon = false;
        } else {
            showTopIcon = true;
        }
        if (ivDeep != null) ivDeep.setVisibility(showTopIcon ? View.VISIBLE : View.GONE);
        if (llDeep != null && llDeep.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) llDeep.getLayoutParams();
            int wantStart = showTopIcon
                    ? (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 8f,
                            clDeep.getResources().getDisplayMetrics())
                    : 0;
            if (mlp.getMarginStart() != wantStart) {
                mlp.setMarginStart(wantStart);
                llDeep.setLayoutParams(mlp);
            }
        }
    }

    /** 屏蔽 ChatLoadingView 切到 DeepSeek 图标，始终保持官方 Amoo 橙球动画。 */
    private static void hookLoadingIconResolver(ClassLoader cl) {
        try {
            Class<?> pCls = Class.forName(C_LOADING_ICON, false, cl);
            Method am = pCls.getDeclaredMethod("a", String.class);
            am.setAccessible(true);
            XposedBridge.hookMethod(am, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object r = p.getResult();
                        if (!(r instanceof Integer)) return;
                        int id = ((Integer) r).intValue();
                        if (id == 0) return;
                        Context app = Hook.app();
                        if (app != null) ensureResources(app);
                        if (sDeepseekLoadingRes > 0 && id == sDeepseekLoadingRes) {
                            p.setResult(Integer.valueOf(0));
                        }
                    } catch (Throwable ignore) { }
                }
            });
        } catch (Throwable t) {
            Hook.log("ThinkUiGate.hookLoadingIcon", t);
        }
    }

    /**
     * 终态 CoT 折叠（y_0: 已完成 Ns ›）：
     * - 多步工具任务：无论中间过渡文本是否多行或带句号，只要最终正文在工具之后（或含思考且无前置正文），一律收进 y_0；
     * - 单轮纯思考任务：思考在正文之前时同样收进 y_0，折叠后只展示「已完成 ›」+ 干净正文。
     */
    private static void hookCotFold(Class<?> mccCls, Class<?> p2Cls) {
        try {
            Method h2m = mccCls.getDeclaredMethod("h2", p2Cls);
            h2m.setAccessible(true);
            XposedBridge.hookMethod(h2m, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (Boolean.TRUE.equals(p.getResult())) return;
                        if (!fShowToolExecuteView.getBoolean(p.thisObject)) return;
                        Object p2 = p.args[0];
                        if (p2 == null) return;
                        String status = String.valueOf(mP2Status.invoke(p2));
                        boolean terminal = "COMPLETED".equals(status) || "CANCELED".equals(status) || "ERROR".equals(status);
                        if (!terminal) return;

                        PartStats st = inspectParts(p2);
                        int lastTool = ((Integer) mMccR1.invoke(p.thisObject, p2)).intValue();
                        int lastFinalText = ((Integer) mMccS0.invoke(p.thisObject, p2)).intValue();

                        if (lastTool >= 0) {
                            if (lastFinalText > lastTool) {
                                p.setResult(Boolean.TRUE);
                            } else if (lastFinalText < 0 && (st.hasThinking || st.textCount == 0 || !"COMPLETED".equals(status))) {
                                p.setResult(Boolean.TRUE);
                            }
                            return;
                        }
                        if (st.hasThinking && (lastFinalText > st.lastThinkingIdx || lastFinalText < 0)) {
                            p.setResult(Boolean.TRUE);
                        }
                    } catch (Throwable ignore) { }
                }
            });
            XposedBridge.log("AmooThinkUi: hooked MessageContentContainer#h2");
        } catch (Throwable t) {
            Hook.log("ThinkUiGate.hookCotFold", t);
        }
    }

    /** 展开 y_0 内部思考文本时用更柔和的次级灰白字色，和最终正文拉开层次。 */
    private static void hookThinkingTextViewStyle(Class<?> mccCls) {
        try {
            Method z1m = mccCls.getDeclaredMethod("z1", String.class);
            z1m.setAccessible(true);
            XposedBridge.hookMethod(z1m, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object r = p.getResult();
                        if (r instanceof TextView) {
                            TextView tv = (TextView) r;
                            tv.setTextColor(0xB3FFFFFF);
                            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                        }
                    } catch (Throwable ignore) { }
                }
            });
        } catch (Throwable t) {
            Hook.log("ThinkUiGate.hookZ1", t);
        }
    }

    private static void captureOfficialAssistantReply(Object p2) {
        try {
            if (p2 == null || mP2Id == null || mP2Status == null || mP2Parts == null) return;
            String status = String.valueOf(mP2Status.invoke(p2));
            if (!"COMPLETED".equals(status)) return;
            String msgId = String.valueOf(mP2Id.invoke(p2));
            if (msgId == null || msgId.isEmpty() || msgId.startsWith("msg-relay-")) return;
            if (Boolean.TRUE.equals(CAPTURED_OFFICIAL.get(msgId))) return;
            Object raw = mP2Parts.invoke(p2);
            if (!(raw instanceof List)) return;
            List<?> parts = (List<?>) raw;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.size(); i++) {
                Object part = parts.get(i);
                if (part == null) continue;
                if (mL2Type == null) {
                    Class<?> l2Cls = part.getClass();
                    mL2Type = method(l2Cls, "g");
                    mL2Thinking = method(l2Cls, "d");
                    mL2ContentObj = method(l2Cls, "c");
                }
                if (!"TEXT".equals(String.valueOf(mL2Type.invoke(part)))) continue;
                Object cObj = mL2ContentObj.invoke(part);
                if (cObj == null) continue;
                try {
                    Method hm = cObj.getClass().getMethod("h");
                    Object txt = hm.invoke(cObj);
                    if (txt instanceof String && !((String) txt).trim().isEmpty()) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(((String) txt).trim());
                    }
                } catch (Throwable ignore) { }
            }
            String full = sb.toString().trim();
            if (full.isEmpty()) return;
            // Strict session binding: never let a history RecyclerView re-bind write into whichever
            // official session happened to be active most recently.
            String cid = "";
            try {
                if (mP2SessionId != null) {
                    Object sid = mP2SessionId.invoke(p2);
                    if (sid instanceof String) cid = ((String) sid).trim();
                }
            } catch (Throwable ignore) { }
            if (cid.isEmpty() || "cv-relay".equals(cid)) return;
            CAPTURED_OFFICIAL.put(msgId, Boolean.TRUE);
            if (full.length() > 6000) full = full.substring(0, 6000) + "…";
            org.json.JSONObject rec = new org.json.JSONObject();
            rec.put("cid", cid);
            rec.put("role", "assistant");
            rec.put("route", "official_auto");
            rec.put("msg_id", msgId);
            rec.put("text", full);
            VsBridge.postAsync(Hook.app(), "/vs/history/record", rec.toString());
        } catch (Throwable ignore) { }
    }

    private static final class PartStats {
        boolean hasThinking;
        boolean hasText;
        boolean hasTool;
        int textCount;
        int lastThinkingIdx = -1;
    }

    private static PartStats inspectParts(Object p2) throws Throwable {
        PartStats st = new PartStats();
        Object raw = mP2Parts.invoke(p2);
        if (!(raw instanceof List)) return st;
        List<?> parts = (List<?>) raw;
        for (int i = 0; i < parts.size(); i++) {
            Object part = parts.get(i);
            if (part == null) continue;
            if (mL2Type == null) {
                Class<?> l2Cls = part.getClass();
                mL2Type = method(l2Cls, "g");
                mL2Thinking = method(l2Cls, "d");
                mL2ContentObj = method(l2Cls, "c");
            }
            String type = String.valueOf(mL2Type.invoke(part));
            if ("THINKING_TEXT".equals(type)) {
                Object t = mL2Thinking.invoke(part);
                if (t instanceof String && ((String) t).trim().length() > 0) {
                    st.hasThinking = true;
                    st.lastThinkingIdx = i;
                }
            } else if ("TOOL".equals(type)) {
                st.hasTool = true;
            } else if ("TEXT".equals(type)) {
                Object cObj = mL2ContentObj.invoke(part);
                if (cObj != null) {
                    try {
                        Method hm = cObj.getClass().getMethod("h");
                        Object txt = hm.invoke(cObj);
                        if (txt instanceof String && ((String) txt).trim().length() > 0) {
                            st.hasText = true;
                            st.textCount++;
                        }
                    } catch (Throwable ignore) { }
                }
            }
        }
        return st;
    }
}

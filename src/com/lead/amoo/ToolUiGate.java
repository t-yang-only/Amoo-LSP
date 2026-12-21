package com.lead.amoo;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 1. 放行自定义工具条目并渲染清晰的中文步骤名称 + 参数摘要；
 * 2. 修复 ToolExecuteGroupView（「已执行 N 个步骤 ›」）展开后动画被打断或热区过小导致的无法折叠问题；
 * 3. 开启单步详情（x1）点击展开/折叠，查看完整参数与执行结果，且保证可随时折叠。
 */
final class ToolUiGate {
    private static volatile boolean installed = false;
    private static volatile int setToolsLogs = 0;

    private ToolUiGate() { }

    private static String argSummary(Object fObj, String nm) {
        try {
            String p = String.valueOf(f(fObj, "parameter"));
            if (p == null || p.isEmpty() || "null".equals(p)) return "";
            org.json.JSONObject o = new org.json.JSONObject(p);
            if ("vs_swipe".equals(nm)) {
                double y1 = o.optDouble("fy1", 0.5);
                double y2 = o.optDouble("fy2", 0.5);
                if (y1 - y2 > 0.08) return "向下浏览";
                if (y2 - y1 > 0.08) return "向上浏览";
                return "滑动翻页";
            }
            if ("vs_tap".equals(nm)) {
                String t = o.optString("text", "").trim();
                if (!t.isEmpty()) return cut(t, 18);
                if (o.has("fx") && o.has("fy")) {
                    return String.format(java.util.Locale.US, "坐标(%.2f,%.2f)",
                            o.optDouble("fx", 0), o.optDouble("fy", 0));
                }
                if (o.has("x") && o.has("y")) {
                    return "坐标(" + o.optInt("x", 0) + "," + o.optInt("y", 0) + ")";
                }
            }
            String[] keys = {"path", "query", "prompt", "app", "cmd", "text", "key", "dir", "keyword"};
            for (int i = 0; i < keys.length; i++) {
                String v = o.optString(keys[i], "").trim();
                if (!v.isEmpty()) return cut(v, 22);
            }
            if (o.has("slot")) {
                String sl = o.optString("slot", "").trim();
                if (!sl.isEmpty() && !"1".equals(sl) && !"0".equals(sl)) return "槽位" + sl;
            }
        } catch (Throwable ignore) { }
        return "";
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String cnName(String nm) {
        if ("vs_open".equals(nm)) return "打开应用";
        if ("vs_list".equals(nm)) return "查看独立显示";
        if ("vs_switch".equals(nm)) return "切换独立显示";
        if ("vs_tap".equals(nm)) return "点击控件";
        if ("vs_type".equals(nm)) return "输入文字";
        if ("vs_key".equals(nm)) return "发送按键";
        if ("vs_see".equals(nm)) return "视觉查看屏幕";
        if ("vs_nodes".equals(nm)) return "读取界面控件";
        if ("vs_cmd".equals(nm)) return "执行手机口令";
        if ("vs_swipe".equals(nm)) return "滑动屏幕";
        if ("vs_close".equals(nm)) return "关闭虚拟屏";
        if ("vs_draw".equals(nm)) return "生成图片";
        if ("vs_search".equals(nm)) return "联网搜索";
        if ("kb_list".equals(nm)) return "浏览知识库";
        if ("kb_read".equals(nm)) return "读取知识库";
        if ("kb_write".equals(nm)) return "写入知识库";
        if ("kb_append".equals(nm)) return "追加知识库";
        if ("kb_edit".equals(nm)) return "编辑知识库";
        if ("kb_search".equals(nm)) return "搜索知识库";
        if ("kb_delete".equals(nm)) return "清理知识库";
        return null;
    }

    private static String f(Object o, String name) {
        try {
            Field fd = o.getClass().getDeclaredField(name);
            fd.setAccessible(true);
            Object v = fd.get(o);
            return String.valueOf(v);
        } catch (Throwable t) { return "?"; }
    }

    private static Field field(Class<?> c, String name) throws Throwable {
        Field fd = c.getDeclaredField(name);
        fd.setAccessible(true);
        return fd;
    }

    static void install(ClassLoader cl) {
        if (installed) return;
        installed = true;
        try {
            Class<?> dt = Class.forName("com.stepos.agentframework.chatui.DisplayTool", false, cl);
            Method m = dt.getDeclaredMethod("m");
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object r = p.getResult();
                        if (r instanceof Boolean && ((Boolean) r).booleanValue()) p.setResult(Boolean.FALSE);
                    } catch (Throwable ignore) { }
                }
            });
        } catch (Throwable t) { Hook.log("ToolUiGate.m", t); }

        try {
            Class<?> comp = Class.forName("com.stepos.agentframework.chatui.DisplayTool$Companion", false, cl);
            for (Method cm : comp.getDeclaredMethods()) {
                if (!"c".equals(cm.getName())) continue;
                cm.setAccessible(true);
                XposedBridge.hookMethod(cm, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object a0 = (p.args != null && p.args.length > 0) ? p.args[0] : null;
                            Object r = p.getResult();
                            if (r != null) {
                                Field df = r.getClass().getDeclaredField("displayName");
                                df.setAccessible(true);
                                Object dn = df.get(r);
                                String dnStr = dn == null ? "" : String.valueOf(dn).trim();
                                String nm = a0 == null ? null : String.valueOf(f(a0, "name"));
                                // Preserve explicit rich displayName sent by ChatRelay (e.g. "步骤 #3 · 点击控件 · 搜索")
                                boolean hasRichFromRelay = !dnStr.isEmpty() && !"null".equals(dnStr)
                                        && (dnStr.contains("·") || dnStr.startsWith("步骤"));
                                if (!hasRichFromRelay) {
                                    String cn = cnName(nm);
                                    if (cn != null) {
                                        String arg = argSummary(a0, nm);
                                        String want = arg.isEmpty() ? cn : cn + " · " + arg;
                                        if (!want.equals(dnStr)) df.set(r, want);
                                    } else if (dnStr.isEmpty() || "null".equals(dnStr)) {
                                        df.set(r, "手机操作");
                                    }
                                }
                            }
                        } catch (Throwable ignore) { }
                    }
                });
            }
        } catch (Throwable t) { Hook.log("ToolUiGate.comp", t); }

        try {
            Class<?> fc = Class.forName("com.stepos.common.FunctionCall", false, cl);
            Method gdn = fc.getDeclaredMethod("getDisplayName");
            gdn.setAccessible(true);
            XposedBridge.hookMethod(gdn, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object r = p.getResult();
                        if (r == null || String.valueOf(r).trim().isEmpty()) {
                            String cn = cnName(String.valueOf(f(p.thisObject, "name")));
                            p.setResult(cn != null ? cn : "手机操作");
                        }
                    } catch (Throwable ignore) { }
                }
            });
        } catch (Throwable t) { Hook.log("ToolUiGate.fc", t); }

        hookToolGroupCollapseReliability(cl);
        hookToolRowDetailToggle(cl);
        XposedBridge.log("AmooToolUi: installed (collapse-guard + detail-toggle)");
    }

    /**
     * 修复 ToolExecuteGroupView（「已执行 N 个步骤 ›」）展开后无法折叠：
     * - 扩大 headerLayout 为全宽 + 上下热区，防止点不到；
     * - 收起时取消冲突动画、在高度异常或大列表时直接收起、280ms 兜底确保 cardLayout GONE + 容器清理。
     */
    private static void hookToolGroupCollapseReliability(ClassLoader cl) {
        try {
            final Class<?> teg = Class.forName("com.stepos.agentframework.chatui.view.ToolExecuteGroupView", false, cl);
            final Field fHeader = field(teg, "headerLayout");
            final Field fCard = field(teg, "cardLayout");
            final Field fIcon = field(teg, "expandIcon");
            final Field fIsExpand = field(teg, "isExpand");
            final Method mL = teg.getDeclaredMethod("L");
            mL.setAccessible(true);

            Constructor<?> ctor = teg.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            XposedBridge.hookMethod(ctor, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        View header = (View) fHeader.get(p.thisObject);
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

            Method em = teg.getDeclaredMethod("E", boolean.class, boolean.class);
            em.setAccessible(true);
            XposedBridge.hookMethod(em, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        boolean wantExpand = Boolean.TRUE.equals(p.args[0]);
                        View card = (View) fCard.get(p.thisObject);
                        if (card != null) {
                            card.animate().cancel();
                            card.clearAnimation();
                        }
                        if (!wantExpand && card != null) {
                            int mh = card.getMeasuredHeight();
                            if (mh <= 0 || mh > 1800) {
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
                        final View card = (View) fCard.get(self);
                        final ImageView icon = (ImageView) fIcon.get(self);
                        if (card == null || wantExpand) return;
                        Runnable enforce = new Runnable() {
                            @Override public void run() {
                                try {
                                    if (fIsExpand.getBoolean(self)) return;
                                    card.animate().cancel();
                                    card.setVisibility(View.GONE);
                                    ViewGroup.LayoutParams lp = card.getLayoutParams();
                                    if (lp != null && lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                                        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                                        card.setLayoutParams(lp);
                                    }
                                    card.setAlpha(1f);
                                    if (icon != null) icon.setRotation(0f);
                                    mL.invoke(self);
                                    card.requestLayout();
                                } catch (Throwable ignore) { }
                            }
                        };
                        if (!animate) enforce.run();
                        else self.postDelayed(enforce, 280L);
                    } catch (Throwable ignore) { }
                }
            });

            for (Method tm : teg.getDeclaredMethods()) {
                if (!"setTools".equals(tm.getName())) continue;
                tm.setAccessible(true);
                XposedBridge.hookMethod(tm, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (setToolsLogs < 12) {
                                setToolsLogs++;
                                Object a0 = (p.args != null && p.args.length > 0) ? p.args[0] : null;
                                if (a0 instanceof java.util.List) {
                                    XposedBridge.log("AmooToolUi: setTools size=" + ((java.util.List<?>) a0).size());
                                }
                            }
                        } catch (Throwable ignore) { }
                    }
                });
            }
        } catch (Throwable t) { Hook.log("ToolUiGate.teg", t); }
    }

    /**
     * 解锁单条步骤（x1）点击展开/折叠详细参数与返回结果，并保证收起动画绝不卡死。
     */
    private static void hookToolRowDetailToggle(ClassLoader cl) {
        try {
            final Class<?> x1Cls = Class.forName("com.stepos.agentframework.chatui.view.x1", false, cl);
            final Field fDisabled = field(x1Cls, "expandDisabled");
            final Field fDetail = field(x1Cls, "detailLayout");
            final Field fIcon = field(x1Cls, "ivToolExpand");
            final Field fTool = field(x1Cls, "tool");

            Constructor<?> ctor = x1Cls.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            XposedBridge.hookMethod(ctor, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        fDisabled.setBoolean(p.thisObject, false);
                        View iv = (View) fIcon.get(p.thisObject);
                        if (iv != null) iv.setVisibility(View.VISIBLE);
                    } catch (Throwable ignore) { }
                }
            });

            Method em = x1Cls.getDeclaredMethod("E", boolean.class);
            em.setAccessible(true);
            XposedBridge.hookMethod(em, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        final View self = (View) p.thisObject;
                        final Object tool = fTool.get(self);
                        final View detail = (View) fDetail.get(self);
                        if (tool == null || detail == null) return;
                        Method mn = tool.getClass().getDeclaredMethod("n");
                        mn.setAccessible(true);
                        boolean expanded = Boolean.TRUE.equals(mn.invoke(tool));
                        if (!expanded) {
                            self.postDelayed(new Runnable() {
                                @Override public void run() {
                                    try {
                                        Object t2 = fTool.get(self);
                                        if (t2 != null && Boolean.TRUE.equals(mn.invoke(t2))) return;
                                        detail.animate().cancel();
                                        detail.setVisibility(View.GONE);
                                        ViewGroup.LayoutParams lp = detail.getLayoutParams();
                                        if (lp != null && lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                                            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                                            detail.setLayoutParams(lp);
                                        }
                                        detail.setAlpha(1f);
                                    } catch (Throwable ignore) { }
                                }
                            }, 320L);
                        }
                    } catch (Throwable ignore) { }
                }
            });
        } catch (Throwable t) { Hook.log("ToolUiGate.x1", t); }
    }
}

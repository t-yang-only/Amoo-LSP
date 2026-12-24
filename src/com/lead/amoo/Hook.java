package com.lead.amoo;

import android.app.Activity;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {

    private static final String TAG = "AmooLsp";
    private static final String PKG = "com.stepos.ailauncher";

    private static final String CLS_AUDIT_I = "com.stepos.agentframework.chatcore.audit.i";
    private static final String CLS_AUDIT_M = "com.stepos.agentframework.chatcore.audit.m";
    private static final String CLS_AUDIT_CLIENT = "com.stepos.agentframework.chatcore.audit.ContentAuditClient";
    private static final String CLS_AUDIT_F = "com.stepos.agentframework.chatcore.audit.f";
    private static final String CLS_REQ = "com.stepos.agentframework.chatcore.agents.z";
    private static final String CLS_MODEL_CFG = "Y7.a$a";

    private static volatile JSONObject sCfg;
    private static volatile long sCfgAt;
    private static volatile Context sApp;

    static void invalidate() {
        sCfg = null;
    }

    private static final java.util.concurrent.atomic.AtomicInteger LOGS = new java.util.concurrent.atomic.AtomicInteger(0);

    static void event(String msg) {
        try {
            if (LOGS.getAndIncrement() < 40) XposedBridge.log(TAG + ": " + msg);
        } catch (Throwable ignore) { }
    }

    static void log(String where, Throwable t) {
        try {
            XposedBridge.log(TAG + ": " + where + " " + Log.getStackTraceString(t));
        } catch (Throwable ignore) { }
    }

    private static Class<?> cls(ClassLoader cl, String name) throws Throwable {
        return Class.forName(name, false, cl);
    }

    private static Class<?> optCls(ClassLoader cl, String name) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static Method method(Class<?> c, String name, Class<?>... params) throws Throwable {
        Method m = c.getDeclaredMethod(name, params);
        m.setAccessible(true);
        return m;
    }

    private static void hook(ClassLoader cl, String className, String name, Class<?>[] params, XC_MethodHook cb) {
        try {
            Class<?> c = cls(cl, className);
            Method m = method(c, name, params);
            XposedBridge.hookMethod(m, cb);
            XposedBridge.log(TAG + ": hooked " + className + "#" + name);
        } catch (Throwable t) {
            log("hook " + className + "#" + name, t);
        }
    }

    static Context app() {
        if (sApp != null) return sApp;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object o = at.getMethod("currentApplication").invoke(null);
            if (o instanceof Context) {
                sApp = (Context) o;
                return sApp;
            }
        } catch (Throwable ignore) { }
        return null;
    }

    static JSONObject cfg() {
        long now = SystemClock.uptimeMillis();
        JSONObject c = sCfg;
        if (c != null && now - sCfgAt < 800L) return c;
        c = CfgClient.get(app());
        sCfg = c;
        sCfgAt = now;
        return c;
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.packageName == null) return;
        try { XposedBridge.log(TAG + ": hp pkg=" + lpparam.packageName + " proc=" + lpparam.processName); } catch (Throwable ignore) { }
        if ("android".equals(lpparam.packageName) || "system".equals(lpparam.packageName)) {
            FreezeHook.install(lpparam.classLoader);
            return;
        }
        if ("com.stepos.ability".equals(lpparam.packageName)) {
            XposedBridge.log(TAG + ": loading pkg=" + lpparam.packageName + " proc=" + lpparam.processName);
            AbilityBusBridge.install(lpparam.classLoader);
            AbilityGate.install(lpparam.classLoader);
            return;
        }
        if (!PKG.equals(lpparam.packageName)) return;
        XposedBridge.log(TAG + ": loading pkg=" + lpparam.packageName + " proc=" + lpparam.processName);
        ClassLoader cl = lpparam.classLoader;
        // 虚拟屏宿主在模块进程（com.lead.amoo.VsService），Amoo 侧只保留 hook 与转发
        hookAudit(cl);
        hookModel(cl);
        hookInput(cl);
        try { ChatGate.install(cl); } catch (Throwable t) { log("chatgate", t); }
        try { BotSidebar.install(cl); } catch (Throwable t) { log("botsidebar", t); }
        try { BotNativeSession.install(cl); } catch (Throwable t) { log("botnativesession", t); }
        try { BotDisplayGate.install(cl); } catch (Throwable t) { log("botdisplaygate", t); }
        XposedBridge.log(TAG + ": installed");
        // At handleLoadPackage time the Application may not exist yet: resolve the context
        // inside the worker (retry), otherwise this block silently never runs.
        new Thread(new Runnable() { @Override public void run() {
            try {
                android.content.Context c0 = null;
                for (int i = 0; i < 40 && c0 == null; i++) {
                    c0 = app();
                    if (c0 == null) try { Thread.sleep(250L); } catch (InterruptedException ignored) { }
                }
                XposedBridge.log(TAG + ": vsbridge ctx=" + (c0 != null));
                if (c0 == null) return;
                try {
                    if (Store.bool(cfg(), Store.K_NET_PROBE, false)) NetProbe.install(c0, cl);
                } catch (Throwable t) { XposedBridge.log(TAG + ": netprobe " + t); }
                VsEntry.install(c0);
                String auto = "false";
                try {
                    android.os.Bundle fb = c0.getContentResolver().call(android.net.Uri.parse(Store.URI), "flag", "vs_autotest", null);
                    if (fb != null) auto = fb.getString("value", "false");
                } catch (Throwable ignore) { }
                if ("true".equals(auto)) VsBridge.autotest(c0); else VsBridge.probe(c0);
            } catch (Throwable t) {
                try { XposedBridge.log(TAG + ": vsbridge failed " + t); } catch (Throwable ignore) { }
            }
        } }).start();
    }

    private static void hookAudit(ClassLoader cl) {
        XC_MethodHook offHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (Store.bool(cfg(), Store.K_AUDIT_OFF, false)) {
                        param.setResult(Boolean.FALSE);
                        event("audit.i." + ((java.lang.reflect.Member) param.method).getName() + " -> false");
                    }
                } catch (Throwable t) {
                    log("audit.i", t);
                }
            }
        };
        hook(cl, CLS_AUDIT_I, "c", new Class<?>[0], offHook);
        hook(cl, CLS_AUDIT_I, "f", new Class<?>[0], offHook);

        hook(cl, CLS_AUDIT_M, "c", new Class<?>[]{Context.class, String.class}, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (Store.bool(cfg(), Store.K_TERMS_OFF, false)
                            && param.args != null && param.args.length > 1
                            && param.args[1] instanceof String) {
                        param.setResult(param.args[1]);
                        event("audit.m.c passthrough len=" + ((String) param.args[1]).length());
                    }
                } catch (Throwable t) {
                    log("audit.m.c", t);
                }
            }
        });

        try {
            Class<?> fCls = cls(cl, CLS_AUDIT_F);
            final Object pass = passInstance(cl, fCls);
            if (pass == null) {
                XposedBridge.log(TAG + ": PASS instance not found, skip ContentAuditClient");
                return;
            }
            Class<?> client = cls(cl, CLS_AUDIT_CLIENT);
            int n = 0;
            for (final Method m : client.getDeclaredMethods()) {
                if (!fCls.isAssignableFrom(m.getReturnType())) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (Store.bool(cfg(), Store.K_AUDIT_OFF, false)) {
                                param.setResult(pass);
                                event("ContentAuditClient." + ((java.lang.reflect.Member) param.method).getName() + " -> PASS");
                            }
                        } catch (Throwable t) {
                            log("audit.client", t);
                        }
                    }
                });
                n++;
            }
            XposedBridge.log(TAG + ": ContentAuditClient hooked n=" + n);
        } catch (Throwable t) {
            log("hookAudit client", t);
        }
    }

    private static Object passInstance(ClassLoader cl, Class<?> fCls) {
        try {
            Class<?> cCls = cls(cl, CLS_AUDIT_F + "$c");
            for (Field f : cCls.getDeclaredFields()) {
                if ((f.getModifiers() & java.lang.reflect.Modifier.STATIC) == 0) continue;
                if (f.getType() == cCls || fCls.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object o = f.get(null);
                    if (o != null) return o;
                }
            }
        } catch (Throwable t) {
            log("passInstance", t);
        }
        return null;
    }

    private static void hookModel(ClassLoader cl) {
        hook(cl, CLS_REQ, "u", new Class<?>[]{boolean.class}, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    String level = Store.str(cfg(), Store.K_THINK, "follow");
                    if (!"follow".equals(level)) {
                        param.args[0] = Boolean.valueOf(!"off".equals(level));
                    }
                    event("RequestParameter.u(" + param.args[0] + ")");
                } catch (Throwable t) {
                    log("req.u", t);
                }
            }
        });
        hook(cl, CLS_REQ, "w", new Class<?>[]{String.class}, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    String model = Store.str(cfg(), Store.K_MODEL, "");
                    if (model.length() > 0) {
                        param.args[0] = model;
                    }
                    event("RequestParameter.w(" + param.args[0] + ")");
                } catch (Throwable t) {
                    log("req.w", t);
                }
            }
        });

        hook(cl, CLS_MODEL_CFG, "a", new Class<?>[0], new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    String model = Store.str(cfg(), Store.K_MODEL, "");
                    if (model.length() > 0) param.setResult(model);
                } catch (Throwable t) {
                    log("y7.a", t);
                }
            }
        });
        hook(cl, CLS_MODEL_CFG, "b", new Class<?>[0], new XC_MethodHook() {
            @Override
            @SuppressWarnings("unchecked")
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    JSONObject c = cfg();
                    String level = Store.str(c, Store.K_THINK, "follow");
                    String mapped = RouteThinkGate.mapOfficialThinking(level);
                    if (mapped == null) return;
                    Object r = param.getResult();
                    if (r instanceof Map) {
                        Map<String, String> copy = new HashMap<String, String>((Map<String, String>) r);
                        copy.put("thinkingLevel", mapped);
                        param.setResult(copy);
                    }
                } catch (Throwable t) {
                    log("y7.b", t);
                }
            }
        });
    }

    private static void hookInput(ClassLoader cl) {
        try {
            Class<?> activity = cls(cl, "android.app.Activity");
            int n = 0;
            for (final Method m : activity.getDeclaredMethods()) {
                if (m.getParameterTypes().length != 0) continue;
                final boolean resume = "onResume".equals(m.getName());
                final boolean pause = "onPause".equals(m.getName());
                if (!resume && !pause) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!pause) return;
                        try {
                            Object o = param.thisObject;
                            if (o instanceof Activity) BotNativeSession.onActivityPaused((Activity) o);
                        } catch (Throwable t) {
                            log("onPause", t);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!resume) return;
                        try {
                            Object o = param.thisObject;
                            if (o instanceof Activity) {
                                InputUi.onActivityResumed((Activity) o);
                                BotNativeSession.onActivityResumed((Activity) o);
                            }
                        } catch (Throwable t) {
                            log("onResume", t);
                        }
                    }
                });
                n++;
            }
            XposedBridge.log(TAG + ": Activity.onResume/onPause hooked n=" + n);
        } catch (Throwable t) {
            log("hookInput onResume", t);
        }

        try {
            Class<?> viewCls = cls(cl, "android.view.View");
            final Class<?> inputCls = cls(cl, "com.stepos.ailauncher.chat.view.BaseInputView");
            final Class<?> rvCls = optCls(cl, "androidx.recyclerview.widget.RecyclerView");
            final Class<?> vp2Cls = optCls(cl, "androidx.viewpager2.widget.ViewPager2");
            final Class<?> ovRootCls = optCls(cl, "com.stepos.ailauncher.container.OverlayRootLayout");
            final Class<?> slideCls = optCls(cl, "com.stepos.launcher.assistant.slidepanel.SlidingPanelLayout");
            final Class<?> threeTileCls = optCls(cl, "com.stepos.ailauncher.task.space.ThreeTileOverlayView");
            int n2 = 0;
            for (final Method m : viewCls.getDeclaredMethods()) {
                if (!"onAttachedToWindow".equals(m.getName()) || m.getParameterTypes().length != 0) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object o = param.thisObject;
                            if (o instanceof android.view.View
                                    && ((rvCls != null && rvCls.isInstance(o))
                                    || (vp2Cls != null && vp2Cls.isInstance(o))
                                    || (ovRootCls != null && ovRootCls.isInstance(o))
                                    || (slideCls != null && slideCls.isInstance(o))
                                    || (threeTileCls != null && threeTileCls.isInstance(o)))) {
                                ((android.view.View) o).setDefaultFocusHighlightEnabled(false);
                            }
                        } catch (Throwable ignore) { }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object o = param.thisObject;
                            if (!inputCls.isInstance(o)) return;
                            if (o instanceof android.view.ViewGroup) {
                                InputUi.onInputAttached((android.view.ViewGroup) o);
                            }
                        } catch (Throwable t) {
                            log("onAttachedToWindow", t);
                        }
                    }
                });
                n2++;
            }
            XposedBridge.log(TAG + ": View.onAttachedToWindow hooked n=" + n2);
        } catch (Throwable t) {
            log("hookInput attach", t);
        }
    }
}

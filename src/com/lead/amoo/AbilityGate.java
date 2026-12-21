package com.lead.amoo;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * ability（com.stepos.ability）进程内的闸门旁路。
 *
 * 背景（方案文档 F45–F49）：这份 ability 构建把 GUI 自动化编译成常量关闭 ——
 * TaskRobotManagerImpl#rejectIfDisabled(String, ITaskProgressCallback) 没有任何条件分支，
 * 直接 onTaskAction(..., "error", ..., "GUI 自动化功能暂未开放") 并 return true；
 * startTask / startTaskV1 / startTaskV1WithSession 以及 AgentBus 的 gui_agent 全汇到这里。
 *
 * 这里只在 persist.stepx.guiagent=1 时把它改成 false（默认不动，保持原厂行为）。
 */
public final class AbilityGate {

    private static final String CLS = "com.stepos.taskrobot.service.TaskRobotManagerImpl";
    private static final String CLS_CB = "com.stepos.taskrobot.common.ITaskProgressCallback";
    private static final String PROP = "persist.stepx.guiagent";

    /** SystemProperties 是 hidden API，编译期不可直接引用，走反射。 */
    private static String prop(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method g = sp.getMethod("get", String.class, String.class);
            Object v = g.invoke(null, key, def);
            return v == null ? def : String.valueOf(v);
        } catch (Throwable t) {
            return def;
        }
    }

    static void install(ClassLoader cl) {
        try {
            Class<?> c = Class.forName(CLS, false, cl);
            Class<?> cb = Class.forName(CLS_CB, false, cl);
            java.lang.reflect.Method m = c.getDeclaredMethod("rejectIfDisabled", String.class, cb);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if ("1".equals(prop(PROP, "0"))) {
                            Object id = p.args != null && p.args.length > 0 ? p.args[0] : null;
                            p.setResult(Boolean.FALSE);
                            Hook.event("ability gate OFF prop=1 taskId=" + id);
                        }
                    } catch (Throwable t) {
                        Hook.log("ability gate before", t);
                    }
                }
            });
            XposedBridge.log("AmooLsp: hooked " + CLS + "#rejectIfDisabled (prop=" + PROP + ")");
            Hook.event("ability gate installed prop=" + prop(PROP, "0"));
        } catch (Throwable t) {
            Hook.log("ability gate install", t);
        }
    }
}
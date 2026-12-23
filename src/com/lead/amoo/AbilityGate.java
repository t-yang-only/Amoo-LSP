package com.lead.amoo;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * ability（com.stepos.ability）进程内的 TaskRobot 闸门旁路（persist.stepx.guiagent=1）。
 * 保持纯 Java + Xposed 最小依赖，满足 GateHarness 离线编译与变异测试契约。
 */
public final class AbilityGate {

    private static final String CLS = "com.stepos.taskrobot.service.TaskRobotManagerImpl";
    private static final String CLS_CB = "com.stepos.taskrobot.common.ITaskProgressCallback";
    private static final String PROP = "persist.stepx.guiagent";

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

    static boolean isCustomToolName(String name) {
        if (name == null || name.isEmpty()) return false;
        return name.startsWith("fs_")
                || name.startsWith("kb_")
                || name.startsWith("vs_")
                || name.startsWith("net_")
                || name.startsWith("shop_")
                || "sys_cmd".equals(name)
                || "ask_user".equals(name);
    }

    static void install(ClassLoader cl) {
        try {
            Class<?> c = Class.forName(CLS, false, cl);
            Class<?> cb = Class.forName(CLS_CB, false, cl);
            Method m = c.getDeclaredMethod("rejectIfDisabled", String.class, cb);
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
        } catch (Throwable t) {
            Hook.log("ability gate install", t);
        }
    }
}

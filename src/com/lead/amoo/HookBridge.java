package com.lead.amoo;

import android.util.Log;

/**
 * 反射调用 Hook 的静态方法。模块自身进程没有 Xposed 运行时，直接引用 Hook 会
 * NoClassDefFoundError（曾导致点模型/开关时闪退）；这里全部包成永不抛异常。
 */
final class HookBridge {
    private static final String TAG = "AmooLsp";
    private HookBridge() { }

    static void invalidate() {
        try {
            Class<?> c = Class.forName("com.lead.amoo.Hook");
            java.lang.reflect.Method m = c.getDeclaredMethod("invalidate");
            m.setAccessible(true);
            m.invoke(null);
        } catch (Throwable ignore) { }
    }

    static void event(String msg) {
        try {
            Class<?> c = Class.forName("com.lead.amoo.Hook");
            java.lang.reflect.Method m = c.getDeclaredMethod("event", String.class);
            m.setAccessible(true);
            m.invoke(null, msg);
        } catch (Throwable t) {
            try { Log.i(TAG, msg); } catch (Throwable ignore) { }
        }
    }

    static void log(String where, Throwable t) {
        try {
            Class<?> c = Class.forName("com.lead.amoo.Hook");
            java.lang.reflect.Method m = c.getDeclaredMethod("log", String.class, Throwable.class);
            m.setAccessible(true);
            m.invoke(null, where, t);
        } catch (Throwable x) {
            try { Log.i(TAG, where + (t == null ? "" : ": " + t)); } catch (Throwable ignore) { }
        }
    }
}

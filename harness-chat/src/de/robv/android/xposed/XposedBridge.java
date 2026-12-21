package de.robv.android.xposed;

import java.lang.reflect.Member;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 离线装置用 XposedBridge：签名与模块 src 里的编译桩逐字一致，
 * 但 hookMethod 会真正登记，runHooked 会真正按 before→original→after 分派。
 */
public final class XposedBridge {

    private static final Map<String, List<XC_MethodHook>> HOOKS = new HashMap<String, List<XC_MethodHook>>();
    private static String lastLog = "";
    public static int installCount = 0;

    public static String lastLog() { return lastLog; }

    public static void log(String text) {
        lastLog = text == null ? "" : text;
        System.out.println("[XLOG] " + text);
    }

    public static void log(Throwable t) {
        lastLog = String.valueOf(t);
        System.out.println("[XLOG] throwable " + t);
    }

    public static XC_MethodHook.Unhook hookMethod(Member m, XC_MethodHook hook) {
        String k = key(m);
        List<XC_MethodHook> l = HOOKS.get(k);
        if (l == null) {
            l = new ArrayList<XC_MethodHook>();
            HOOKS.put(k, l);
        }
        l.add(hook);
        installCount++;
        System.out.println("[XLOG] hookMethod " + k);
        return hook.new Unhook();
    }

    public static void hookAllMethods(Class<?> clazz, String methodName, XC_MethodHook hook) {
        System.out.println("[XLOG] hookAllMethods unsupported in harness " + clazz.getName() + "#" + methodName);
    }

    public static boolean hasHook(Member m) {
        return HOOKS.containsKey(key(m));
    }

    private static String key(Member m) {
        return m.getDeclaringClass().getName() + "#" + m.getName();
    }

    /** ART 侧的等价分派：before → (置结果则跳过原实现) → after。 */
    public static Object runHooked(Member m, Object thisObject, Object[] args, Supplier<Object> original) throws Throwable {
        XC_MethodHook.MethodHookParam p = new XC_MethodHook.MethodHookParam();
        p.method = m;
        p.args = args;
        p.thisObject = thisObject;
        List<XC_MethodHook> hs = HOOKS.get(key(m));
        if (hs != null) {
            for (XC_MethodHook h : hs) {
                h.beforeHookedMethod(p);
            }
        }
        if (!p.hasResult() && p.getThrowable() == null) {
            try {
                p.setResult(original.get());
            } catch (Throwable t) {
                p.setThrowable(t);
            }
        }
        if (hs != null) {
            for (XC_MethodHook h : hs) {
                h.afterHookedMethod(p);
            }
        }
        if (p.getThrowable() != null) {
            throw p.getThrowable();
        }
        return p.getResult();
    }
}

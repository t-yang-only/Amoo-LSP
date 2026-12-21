package de.robv.android.xposed;

import java.lang.reflect.Member;

public final class XposedBridge {
    public static void log(String s) { }
    public static void hookMethod(Member m, XC_MethodHook cb) { }
}

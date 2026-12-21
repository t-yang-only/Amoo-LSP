package de.robv.android.xposed;

import java.lang.reflect.Member;

/** 离线装置用：能真正承载 before/after 的 XC_MethodHook（不是模块里的空壳）。 */
public abstract class XC_MethodHook {

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    public static class MethodHookParam {
        public Member method;
        public Object[] args;
        public Object thisObject;
        private Object result;
        private Throwable throwable;
        private boolean resultSet;

        public Object getResult() { return result; }
        public void setResult(Object r) { result = r; throwable = null; resultSet = true; }
        public boolean hasResult() { return resultSet; }
        public Throwable getThrowable() { return throwable; }
        public void setThrowable(Throwable t) { throwable = t; result = null; }
    }

    public class Unhook {
        public Member getHookedMethod() { return null; }
        public XC_MethodHook getCallback() { return XC_MethodHook.this; }
        public void unhook() { }
    }
}

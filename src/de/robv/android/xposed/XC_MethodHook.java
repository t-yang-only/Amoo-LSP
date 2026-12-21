package de.robv.android.xposed;

import java.lang.reflect.Member;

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

        public Object getResult() { return result; }
        public void setResult(Object r) { result = r; throwable = null; }
        public Throwable getThrowable() { return throwable; }
        public void setThrowable(Throwable t) { throwable = t; result = null; }
    }

    public class Unhook {
        public Member getHookedMethod() { return null; }
        public XC_MethodHook getCallback() { return XC_MethodHook.this; }
        public void unhook() { }
    }
}

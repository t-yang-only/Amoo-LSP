package com.stepos.agentframework.adapter.coze;

import de.robv.android.xposed.XposedBridge;

/** harness 替身：CozeClient 与其 Companion（dex 名 CozeClient$a）。 */
public final class CozeClient {

    public static final String DEFAULT_URL = "https://api.coze.cn/";

    public static final class a {

        public String b() {
            try {
                java.lang.reflect.Method m = CozeClient.a.class.getDeclaredMethod("b");
                Object r = XposedBridge.runHooked(m, this, new Object[0],
                        new java.util.function.Supplier<Object>() {
                            public Object get() {
                                return CozeClient.DEFAULT_URL;
                            }
                        });
                return (String) r;
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        }
    }

    public static final a Companion = new a();
}

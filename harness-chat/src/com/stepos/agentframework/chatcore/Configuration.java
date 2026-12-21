package com.stepos.agentframework.chatcore;

import de.robv.android.xposed.XposedBridge;

/** harness 替身：Configuration$a 的 setter a(String)，真实签名见 _chatgate_sig.py。
 *  忠实点：方法真正消费的是（可能被 hook 改过的）实参数组。 */
public final class Configuration {

    public static final class a {

        public String lastAgentType = "remote";

        public a a(String value) {
            final Object[] args = new Object[] { value };
            try {
                java.lang.reflect.Method m =
                        Configuration.a.class.getDeclaredMethod("a", String.class);
                Object r = XposedBridge.runHooked(m, this, args,
                        new java.util.function.Supplier<Object>() {
                            public Object get() { return Configuration.a.this; }
                        });
                lastAgentType = (String) args[0];
                System.out.println("[TGT] Configuration.a consumed agentType=" + lastAgentType);
                return (Configuration.a) r;
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        }
    }
}
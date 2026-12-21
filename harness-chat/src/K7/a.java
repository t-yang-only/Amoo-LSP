package K7;

import android.content.Context;

import de.robv.android.xposed.XposedBridge;

/** harness 替身：SDK 引导门面 a#a(Context, AgentFrameworkConfig, List<ApiType>)。
 *  忠实点：从（可能被 hook 改过的）实参数组里读列表。 */
public final class a {

    public static final a INSTANCE = new a();

    public static int lastSize = -1;
    public static boolean lastHasCoze = false;

    public void a(Context context, com.stepos.agentframework.chatcore.session.a config, java.util.List list) {
        final Object[] args = new Object[] { context, config, list };
        try {
            java.lang.reflect.Method m = a.class.getDeclaredMethod("a",
                    Context.class, com.stepos.agentframework.chatcore.session.a.class, java.util.List.class);
            XposedBridge.runHooked(m, this, args,
                    new java.util.function.Supplier<Object>() {
                        public Object get() { return null; }
                    });
            Object raw = args[2];
            java.util.List l = raw instanceof java.util.List ? (java.util.List) raw : null;
            int n = l == null ? -1 : l.size();
            boolean has = false;
            if (l != null) {
                for (Object o : l) {
                    if (o != null && "COZE".equals(String.valueOf(o))) has = true;
                }
            }
            lastSize = n;
            lastHasCoze = has;
            System.out.println("[TGT] K7.a apiTypes size=" + n + " hasCoze=" + has);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }
}
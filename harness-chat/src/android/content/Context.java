package android.content;

/** harness stub：只提供 McpAbility/AbilityLab 需要的最小成员。 */
public class Context {

    public static final int BIND_AUTO_CREATE = 1;

    public ClassLoader getClassLoader() {
        return Context.class.getClassLoader();
    }

    public boolean bindService(Intent intent, ServiceConnection conn, int flags) {
        return false;
    }
}
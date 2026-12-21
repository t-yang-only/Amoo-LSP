package android.content;

/** harness stub：ComponentName 只存包名与类名。 */
public class ComponentName {

    public final String pkg;
    public final String cls;

    public ComponentName(String pkg, String cls) {
        this.pkg = pkg;
        this.cls = cls;
    }
}

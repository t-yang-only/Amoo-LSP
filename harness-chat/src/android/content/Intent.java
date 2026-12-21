package android.content;

/** harness stub：Intent 只保留 action + component。 */
public class Intent {

    public String action;
    public ComponentName component;

    public Intent(String action) {
        this.action = action;
    }

    public Intent setComponent(ComponentName c) {
        this.component = c;
        return this;
    }
}

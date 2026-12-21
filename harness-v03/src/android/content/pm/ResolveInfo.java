package android.content.pm;

public class ResolveInfo {
    public ActivityInfo activityInfo = new ActivityInfo();
    public CharSequence loadLabel(Object pm) { return ""; }
    public static class ActivityInfo {
        public String packageName = "";
        public String name = "";
    }
}

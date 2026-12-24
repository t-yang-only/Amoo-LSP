package android.content;

public class Intent {
    public static final String ACTION_MAIN = "android.intent.action.MAIN";
    public static final String CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER";
    public static final int FLAG_RECEIVER_FOREGROUND = 0x10000000;
    public static final int FLAG_ACTIVITY_NEW_TASK = 0x10000000;
    public static final int FLAG_ACTIVITY_SINGLE_TOP = 0x20000000;
    public String className = "";
    public String pkg = "";
    public String action = "";
    public int flags = 0;
    public java.util.Map<String, String> extras = new java.util.HashMap<String, String>();
    public Intent() { }
    public Intent(String action) { this.action = action == null ? "" : action; }
    public Intent setAction(String action) { this.action = action == null ? "" : action; return this; }
    public String getAction() { return action; }
    public String getStringExtra(String name) { return name == null ? null : extras.get(name); }
    public android.net.Uri getData() { return null; }
    public Intent addCategory(String c) { return this; }
    public Intent setPackage(String pkg) { this.pkg = pkg == null ? "" : pkg; return this; }
    public Intent setClassName(String pkg, String cls) { this.pkg = pkg == null ? "" : pkg; this.className = cls == null ? "" : cls; return this; }
    public Intent addFlags(int flags) { this.flags |= flags; return this; }
    public Intent putExtra(String name, String value) { if (name != null) extras.put(name, value); return this; }
    public Intent putExtra(String name, int value) { if (name != null) extras.put(name, String.valueOf(value)); return this; }
}

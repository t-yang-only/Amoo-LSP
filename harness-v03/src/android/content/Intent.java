package android.content;

public class Intent {
    public static final String ACTION_MAIN = "android.intent.action.MAIN";
    public static final String CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER";
    public static final int FLAG_RECEIVER_FOREGROUND = 0x10000000;
    public Intent(String action) { }
    public Intent addCategory(String c) { return this; }
    public Intent setPackage(String pkg) { return this; }
    public Intent addFlags(int flags) { return this; }
    public Intent putExtra(String name, String value) { return this; }
    public Intent putExtra(String name, int value) { return this; }
}

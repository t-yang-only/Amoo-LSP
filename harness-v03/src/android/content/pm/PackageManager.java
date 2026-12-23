package android.content.pm;

import android.content.Intent;
import java.util.Collections;
import java.util.List;

public class PackageManager {
    public static class NameNotFoundException extends Exception { }
    public Intent getLaunchIntentForPackage(String pkg) { return null; }
    public ApplicationInfo getApplicationInfo(String pkg, int flags) { return null; }
    public Object getPackageInfo(String pkg, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    public List<ResolveInfo> queryIntentActivities(Intent i, int flags) {
        return Collections.emptyList();
    }
}

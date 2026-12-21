package android.content.pm;

import android.content.Intent;
import java.util.Collections;
import java.util.List;

public class PackageManager {
    public Intent getLaunchIntentForPackage(String pkg) { return null; }
    public List<ResolveInfo> queryIntentActivities(Intent i, int flags) {
        return Collections.emptyList();
    }
}

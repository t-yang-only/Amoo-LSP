package android.content;

import android.content.pm.PackageManager;
import java.io.File;

public class Context {
    public static final int MODE_PRIVATE = 0;
    private final File dir;
    public static java.util.List<Intent> started = new java.util.ArrayList<Intent>();
    public Context() {
        this.dir = new File(System.getProperty("java.io.tmpdir"), "amoo_v03_ctx_" + System.nanoTime());
        this.dir.mkdirs();
    }
    public Context getApplicationContext() { return this; }
    public File getFilesDir() { return dir; }
    public SharedPreferences getSharedPreferences(String name, int mode) { return new SharedPreferences(); }
    public PackageManager getPackageManager() { return new PackageManager(); }
    public ContentResolver getContentResolver() { return new ContentResolver(); }
    public void sendBroadcast(Intent intent) { }
    public void startActivity(Intent intent) { if (intent != null) started.add(intent); }
}

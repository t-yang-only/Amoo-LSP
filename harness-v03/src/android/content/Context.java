package android.content;

import java.io.File;

public class Context {
    public static final int MODE_PRIVATE = 0;
    private final File dir;
    public Context() {
        this.dir = new File(System.getProperty("java.io.tmpdir"), "amoo_v03_ctx_" + System.nanoTime());
        this.dir.mkdirs();
    }
    public File getFilesDir() { return dir; }
    public SharedPreferences getSharedPreferences(String name, int mode) { return new SharedPreferences(); }
}

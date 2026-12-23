package android.graphics;

import java.io.OutputStream;

public class Bitmap {
    public enum Config { RGB_565, ARGB_8888 }
    public enum CompressFormat { JPEG, PNG }
    private final int w, h;
    private final Config cfg;
    private final boolean mutable;
    public Bitmap(int w, int h, Config cfg, boolean mutable) { this.w = w; this.h = h; this.cfg = cfg; this.mutable = mutable; }
    public int getWidth() { return w; }
    public int getHeight() { return h; }
    public Config getConfig() { return cfg; }
    public boolean isMutable() { return mutable; }
    public Bitmap copy(Config c, boolean m) { return new Bitmap(w, h, c, m); }
    public static Bitmap createScaledBitmap(Bitmap s, int nw, int nh, boolean filter) { return new Bitmap(nw, nh, s.cfg, true); }
    public static Bitmap createBitmap(Bitmap s, int x, int y, int w, int h) { return new Bitmap(w, h, s.cfg, true); }
    public boolean compress(CompressFormat fmt, int q, OutputStream out) { return true; }
    public void recycle() { }
}

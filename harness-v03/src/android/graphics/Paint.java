package android.graphics;

public class Paint {
    public static final int ANTI_ALIAS_FLAG = 1;
    public enum Style { FILL, STROKE }
    public enum Align { LEFT, CENTER, RIGHT }
    public static class FontMetrics { public float ascent = -12f; public float descent = 4f; }
    public Paint() { }
    public Paint(int flags) { }
    public void setStyle(Style s) { }
    public void setStrokeWidth(float w) { }
    public void setColor(int c) { }
    public void setTextSize(float s) { }
    public void setFakeBoldText(boolean b) { }
    public void setTextAlign(Align a) { }
    public FontMetrics getFontMetrics() { return new FontMetrics(); }
    public float measureText(String s) { return s == null ? 0f : s.length() * 8f; }
}

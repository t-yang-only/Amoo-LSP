package android.graphics;

public class Canvas {
    public int linesDrawn;
    public int textsDrawn;
    public Canvas(Bitmap bmp) { }
    public void drawLine(float x0, float y0, float x1, float y1, Paint p) { linesDrawn++; }
    public void drawRoundRect(RectF r, float rx, float ry, Paint p) { }
    public void drawText(String text, float x, float y, Paint p) { textsDrawn++; }
}

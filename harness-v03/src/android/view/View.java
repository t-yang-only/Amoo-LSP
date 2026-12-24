package android.view;

import android.content.Context;

public class View {
    private Context ctx;
    public View() { }
    public View(Context c) { this.ctx = c; }
    public Context getContext() { return ctx; }
}

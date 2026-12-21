package com.lead.amoo;

import android.content.Context;

import java.net.URLEncoder;

/** Small internal API for Amoo code: no hand-built paths/extras outside this class. */
final class VsApi {
    private VsApi() { }

    static String open(Context c, String pkg) {
        String p = (pkg == null || pkg.isEmpty()) ? "com.android.settings" : pkg;
        return VsBridge.get(c, "/vs/create") + " | " + VsBridge.get(c, "/vs/launch?pkg=" + p);
    }

    static String see(Context c) { return VsBridge.get(c, "/vs/see"); }

    static String tap(Context c, float fx, float fy) {
        return VsBridge.get(c, "/vs/tap?fx=" + fx + "&fy=" + fy);
    }

    static String type(Context c, String text) {
        try {
            return VsBridge.get(c, "/vs/type?text=" + URLEncoder.encode(text == null ? "" : text, "UTF-8"));
        } catch (Throwable t) { return "{\"ok\":false,\"error\":\"" + t + "\"}"; }
    }

    static String close(Context c) { return VsBridge.get(c, "/vs/close"); }

    static String status(Context c) { return VsBridge.get(c, "/vs/status"); }
}

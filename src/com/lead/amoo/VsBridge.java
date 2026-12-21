package com.lead.amoo;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Amoo-side conduit: ask the module (content provider) where the root helper is, then talk to it.
 * Runs inside Amoo's process, so it must not touch the helper directly.
 */
final class VsBridge {
    private static final String TAG = "AmooVsBridge";

    static final class Endpoint {
        int port;
        String token;
        boolean running;
    }

    static Endpoint endpoint(Context ctx) {
        Endpoint e = new Endpoint();
        try {
            Bundle b = ctx.getContentResolver().call(Uri.parse(Store.URI), "vs", null, null);
            if (b != null) {
                e.port = b.getInt("port", 0);
                e.token = b.getString("token", "");
                e.running = b.getBoolean("running", false);
            }
        } catch (Throwable t) {
            Log.w(TAG, "provider vs failed: " + t);
        }
        return e;
    }

    static String get(Context ctx, String path) {
        Endpoint e = endpoint(ctx);
        if (e.port <= 0) return "{\"ok\":false,\"error\":\"no endpoint\"}";
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + e.port + path).openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(8000);
            c.setRequestProperty("X-Amoo-Vs", e.token);
            InputStream in = c.getInputStream();
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
            in.close();
            return sb.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + String.valueOf(t).replace("\"", "'") + "\"}";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** One-shot probe at Amoo start: proves Amoo -> provider -> root helper. */
    static void probe(Context ctx) {
        Endpoint e = endpoint(ctx);
        Log.i(TAG, "endpoint port=" + e.port + " running=" + e.running + " tokenLen=" + (e.token == null ? 0 : e.token.length()));
        if (e.running) Log.i(TAG, "ping=" + get(ctx, "/vs/ping"));
    }

    /** Debug autotest (pref vs_autotest): create -> launch -> see -> close, all from Amoo's process. */
    static void autotest(Context ctx) {
        Log.i(TAG, "autotest create=" + get(ctx, "/vs/create"));
        Log.i(TAG, "autotest launch=" + get(ctx, "/vs/launch?pkg=com.android.settings"));
        try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
        Log.i(TAG, "autotest see=" + get(ctx, "/vs/see"));
        Log.i(TAG, "autotest close=" + get(ctx, "/vs/close"));
    }
}
